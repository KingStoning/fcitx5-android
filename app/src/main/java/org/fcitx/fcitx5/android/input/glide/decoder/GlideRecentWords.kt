/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.exp
import kotlin.math.ln

/**
 * Letters of the words that the user has accepted lately, because people repeat words. It must stay in memory:
 * never store or log it. A few hundred words at most, older ones count less. Not thread safe.
 */
class GlideRecentWords {
    private val weights = HashMap<String, Float>()

    /** Sum of [weights] */
    private var total = 0f

    /** Weight of the next word. It grows, so that all older ones lose weight without being changed. */
    private var next = 1f

    val size get() = weights.size

    /**
     * Must be called once for each glide that was accepted
     * @param keys as in [GlideResult.keys]
     * @param confirmed user has picked [keys] among other results
     * @param probability of [keys] according to the decoder. A mistake that nobody noticed should not repeat itself.
     */
    fun observe(keys: String, confirmed: Boolean, probability: Float) {
        // also false for NaN
        if (keys.isEmpty() || !(probability >= 0f)) return
        val weight = next * if (confirmed) 1f else minOf(probability, 1f)
        weights[keys] = (weights[keys] ?: 0f) + weight
        total += weight
        next *= GROWTH
        if (weights.size > MAX_WORDS || next > MAX_NEXT) forgetOldest()
    }

    fun clear() {
        weights.clear()
        total = 0f
        next = 1f
    }

    private fun forgetOldest() {
        val limit = weights.values.sorted()[weights.size / 4]
        weights.values.removeAll { it <= limit }
        weights.entries.forEach { it.setValue(it.value / next) }
        total = weights.values.sum()
        next = 1f
    }

    /**
     * `-ln P` of a word. P is its share among the recent words, mixed with the one of the language data as if that were
     * the experience with [PRIOR] words.
     * @param cost of the word according to the language data
     */
    internal fun cost(keys: String, cost: Float) =
        -ln((PRIOR * next * exp(-cost) + (weights[keys] ?: 0f)) / (PRIOR * next + total))

    /**
     * Like [cost], with auxiliary-code support: if [keys] was observed directly, uses at least its full weight
     * and never returns a positive penalty above [wordCost]; otherwise blends [AUX_BASE_BLEND] of [baseKeys]'s
     * weight so recently typed base words give a mild boost without overwhelming exact auxiliary hits.
     */
    internal fun costWithAux(keys: String, baseKeys: String, wordCost: Float): Float {
        val exact = weights[keys]
        val baseBlend = if (baseKeys.isNotEmpty()) (weights[baseKeys] ?: 0f) * AUX_BASE_BLEND else 0f
        val weight = if (exact != null) maxOf(exact, baseBlend) else baseBlend
        val raw = -ln((PRIOR * next * exp(-wordCost) + weight) / (PRIOR * next + total))
        return if (exact != null && raw > wordCost) wordCost else raw
    }

    /** The same for several words that were found in one trace: they may also have been accepted as a whole */
    internal fun jointCost(keys: String, cost: Float): Float {
        val weight = weights[keys] ?: return cost
        return -ln(exp(-cost) + weight / (PRIOR * next + total))
    }

    // fitted to messages of people who were not used for the final test, anything from half to twice as much works
    private companion object {
        const val PRIOR = 200f

        /** Half of the weight is lost after 300 words */
        const val GROWTH = 1.0023f

        /** Fraction of base-word weight applied when exact auxiliary keys were not observed */
        const val AUX_BASE_BLEND = 0.25f

        const val MAX_WORDS = 1000
        const val MAX_NEXT = 10000f
    }
}
