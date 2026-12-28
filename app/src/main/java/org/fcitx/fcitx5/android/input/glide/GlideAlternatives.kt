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
        // Never emit two alternative chips with the same display text. Candidates whose text
        // matches `best.text` are excluded except for at most one aux lock reading when `!best.hasAux`.
        val seenTexts = HashSet<String>()
        val candidates = ArrayList<GlideResult>()
        for (i in 1 until results.size) {
            val r = results[i]
            if (r.text == best.text && (best.hasAux || !r.hasAux)) continue
            if (seenTexts.add(r.text)) {
                candidates += r
            }
        }
        val likely = candidates.filter { it.probability >= MIN_PROBABILITY }
        val distinctLikely = likely.filter { it.text != best.text }
        val chosen = if (distinctLikely.size >= maxCount) {
            distinctLikely.take(maxCount)
        } else {
            likely.take(maxCount)
        }
        if (best.hasAux || chosen.any { it.hasAux && it.text != best.text }) return chosen

        // Prefer a distinct-text aux homophone (e.g. `viFdc` -> `指导` when best is `vidc` -> `知道`),
        // never letting a same-text aux variant (`viUdc` -> `知道`) suppress or displace it.
        val distinctAux = candidates.find {
            it.hasAux && it.text != best.text && it.probability >= MIN_AUX_PROBABILITY
        }
        if (distinctAux != null) {
            return when {
                chosen.size < maxCount -> chosen + distinctAux
                chosen.any { it.text == best.text } -> chosen.filter { it.text != best.text } + distinctAux
                distinctAux.probability >= MIN_AUX_RATIO * chosen.last().probability ->
                    chosen.dropLast(1) + distinctAux
                else -> chosen
            }
        }

        if (chosen.any { it.hasAux }) return chosen
        val sameTextAux = candidates.find { it.hasAux && it.probability >= MIN_AUX_PROBABILITY }
            ?: return chosen
        return when {
            chosen.size < maxCount -> chosen + sameTextAux
            sameTextAux.probability >= MIN_AUX_RATIO * chosen.last().probability ->
                chosen.dropLast(1) + sameTextAux
            else -> chosen
        }
    }

    private val GlideResult.hasAux get() = keys.any { it in 'A'..'Z' }
}
