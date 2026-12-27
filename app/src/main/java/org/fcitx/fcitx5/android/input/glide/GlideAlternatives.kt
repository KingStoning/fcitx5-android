/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult

/** Decides which of the other readings of a glide are offered next to the best one */
object GlideAlternatives {
    /** Number of results the decoder should be asked for */
    const val RESULTS = 16

    private const val MIN_PROBABILITY = 0.01f

    // Auxiliary letters are easily taken for another syllable. Who types them wants to see them, even if they are not
    // likely, unless they would take the place of a much better reading.
    private const val MIN_AUX_PROBABILITY = 0.002f
    private const val MIN_AUX_RATIO = 0.05f

    /** @param results of one glide, the best one first */
    fun choose(results: List<GlideResult>, maxCount: Int): List<GlideResult> {
        if (maxCount <= 0 || results.isEmpty()) return emptyList()
        val best = results[0]
        // chips with the same text would look like a mistake, except keeping the top aux reading
        // whose display text matches a non-aux best result (e.g. "niR" vs "ni" -> "你")
        val seenNonAux = HashSet<String>()
        val seenAux = HashSet<String>()
        val different = results.filter {
            if (it.hasAux) seenAux.add(it.text) else seenNonAux.add(it.text)
        }.filterIndexed { index, r ->
            index == 0 || r.text != best.text || (r.hasAux && !best.hasAux)
        }
        val chosen = different.drop(1).filter { it.probability >= MIN_PROBABILITY }.take(maxCount)
        if (best.hasAux || chosen.any { it.hasAux }) return chosen
        val aux = different.drop(1).find { it.hasAux && it.probability >= MIN_AUX_PROBABILITY }
            ?: return chosen
        return when {
            chosen.size < maxCount -> chosen + aux
            aux.probability >= MIN_AUX_RATIO * chosen.last().probability -> chosen.dropLast(1) + aux
            else -> chosen
        }
    }

    private val GlideResult.hasAux get() = keys.any { it in 'A'..'Z' }
}
