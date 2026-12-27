/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

/**
 * Centers of the 26 letter keys (index 0 is `a`), in the coordinate space of [GlidePath].
 */
class GlideLayout(
    val centerX: FloatArray,
    val centerY: FloatArray,
    val keyWidth: Float,
    val keyHeight: Float
)

/**
 * Finger trace. Only the first [size] elements are used, [t] is in milliseconds and never decreases.
 */
class GlidePath(
    val x: FloatArray,
    val y: FloatArray,
    val t: IntArray,
    val size: Int = x.size
)

/**
 * How the user types auxiliary codes after a syllable. The trace and the results are the same in both modes:
 * a trace has no slash, and [GlideResult.keys] has auxiliary letters in uppercase, which Rime understands in both.
 */
enum class GlideAux {
    /** don't look for auxiliary codes */
    Off,

    /** letters directly after the syllable: `nirx` */
    Direct,

    /** letters separated by a slash: `ni/rx` */
    Slash
}

/**
 * What is known about the text before the trace
 *
 * @param pendingInitial first letter (`a`..`z`) of a syllable that was typed without its second one,
 * or `\u0000`. Results may complete it, in that case [GlideResult.keys] starts with the second letter.
 * @param previousSyllable two letter code of the syllable right before the trace, or an empty string
 * @param previousText text right before the trace, the last few characters are enough. Empty if unknown
 */
class GlideContext(
    val aux: GlideAux = GlideAux.Off,
    val pendingInitial: Char = '\u0000',
    val previousSyllable: String = "",
    val previousText: String = ""
)

/**
 * @param keys what should be typed, one character per key: `a`..`z`, auxiliary letters as `A`..`Z` (`niRX`)
 * @param text most likely text of [keys]. For display only, the real candidates come from Rime.
 * @param cost lower is better
 * @param probability estimated chance that [keys] is what the user meant, results of one trace sum up to 1 at most
 */
class GlideResult(
    val keys: String,
    val text: String,
    val cost: Float,
    val probability: Float
)

/**
 * Turns a finger trace into key sequences. Implementations may reuse buffers:
 * call [decode] from one thread at a time.
 */
interface GlideEngine {
    /**
     * @return best result first, all with different [GlideResult.keys]; empty if nothing fits
     */
    fun decode(
        path: GlidePath,
        layout: GlideLayout,
        context: GlideContext = GlideContext(),
        maxResults: Int = 4
    ): List<GlideResult>
}
