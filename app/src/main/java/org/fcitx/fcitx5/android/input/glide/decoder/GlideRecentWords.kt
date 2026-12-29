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

    /** How sure it is that they were meant, as a number of uses, in the same unit */
    private val trust = HashMap<String, Float>()

    /** Sum of [weights] */
    private var total = 0f

    /** Weight of the next word. It grows, so that all older ones lose weight without being changed. */
    private var next = 1f

    /** What has been undone since something was accepted, the latest at the end */
    private val rejected = LinkedHashSet<String>()

    val size get() = weights.size

    /** Whether nothing is known that could change a cost */
    internal val isEmpty get() = weights.isEmpty() && rejected.isEmpty()

    /**
     * Must be called once for each glide that was accepted
     * @param keys as in [GlideResult.keys]
     * @param confirmed user has picked [keys] among other results
     * @param probability of [keys] according to the decoder. A mistake that nobody noticed should not repeat itself.
     */
    fun observe(keys: String, confirmed: Boolean, probability: Float) {
        // also false for NaN
        if (keys.isEmpty() || !(probability >= 0f)) return
        rejected.clear()
        val weight = next * if (confirmed) 1f else UNCONFIRMED * minOf(probability, 1f)
        weights[keys] = (weights[keys] ?: 0f) + weight
        trust[keys] = (trust[keys] ?: 0f) + if (confirmed) next * CONFIRMED_USES else weight
        total += weight
        next *= GROWTH
        if (weights.size > MAX_WORDS || next > MAX_NEXT) forgetOldest()
    }

    /**
     * Must be called when the user has undone a glide that was read as [keys], or picked something else instead.
     * What has been learned from them before may have been a mistake that nobody noticed, and the next glide is probably
     * another try, so they are less likely until something is accepted.
     */
    fun reject(keys: String) {
        if (keys.isEmpty()) return
        rejected.remove(keys)
        rejected.add(keys)
        if (rejected.size > MAX_REJECTED) rejected.remove(rejected.first())
        val weight = weights.remove(keys) ?: return
        val rest = weight * REJECTED
        weights[keys] = rest
        trust[keys] = (trust[keys] ?: 0f) * REJECTED
        total = maxOf(total - weight + rest, 0f)
    }

    /** Added to the cost of a trace that is read as [keys] */
    internal fun retryCost(keys: String) = if (keys in rejected) RETRY else 0f

    fun clear() {
        rejected.clear()
        weights.clear()
        trust.clear()
        total = 0f
        next = 1f
    }

    private fun forgetOldest() {
        val limit = weights.values.sorted()[weights.size / 4]
        weights.values.removeAll { it <= limit }
        trust.keys.retainAll(weights.keys)
        weights.entries.forEach { it.setValue(it.value / next) }
        trust.entries.forEach { it.setValue(it.value / next) }
        total = weights.values.sum()
        next = 1f
    }

    /**
     * `-ln P` of a word. P is its share among the recent words, mixed with the one of the language data as if that were
     * the experience with [PRIOR] words.
     * @param cost of the word according to the language data
     */
    internal fun cost(keys: String, cost: Float) = cost(weights[keys] ?: 0f, trust[keys] ?: 0f, cost)

    private fun cost(weight: Float, trust: Float, cost: Float): Float {
        val raw = -ln((PRIOR * next * exp(-cost) + weight) / (PRIOR * next + total))
        // A rare word would gain so much from a single use that the trace hardly mattered anymore: once read wrong, it
        // would come back whatever the finger does
        return maxOf(raw, cost - maxGain(trust))
    }

    /** It takes several uses to be sure, or one where the user has picked the word */
    private fun maxGain(trust: Float) = GAIN * ln(1 + trust / next)

    /**
     * Like [cost], with auxiliary-code support: if [keys] was observed directly, uses at least its full weight
     * and never returns a positive penalty above [wordCost]; otherwise blends [AUX_BASE_BLEND] of [baseKeys]'s
     * weight so recently typed base words give a mild boost without overwhelming exact auxiliary hits.
     */
    internal fun costWithAux(keys: String, baseKeys: String, wordCost: Float): Float {
        val exact = weights[keys]
        val baseBlend = if (baseKeys.isNotEmpty()) (weights[baseKeys] ?: 0f) * AUX_BASE_BLEND else 0f
        val weight = if (exact != null) maxOf(exact, baseBlend) else baseBlend
        val base = if (baseKeys.isNotEmpty()) (trust[baseKeys] ?: 0f) * AUX_BASE_BLEND else 0f
        val raw = cost(weight, maxOf(trust[keys] ?: 0f, base), wordCost)
        return if (exact != null && raw > wordCost) wordCost else raw
    }

    /** The same for several words that were found in one trace: they may also have been accepted as a whole */
    internal fun jointCost(keys: String, cost: Float): Float {
        val weight = weights[keys] ?: return cost
        return maxOf(-ln(exp(-cost) + weight / (PRIOR * next + total)), cost - maxGain(trust[keys] ?: 0f))
    }

    // fitted to messages of people who were not used for the final test, anything from half to twice as much works
    private companion object {
        const val PRIOR = 200f

        /** Half of the weight is lost after 300 words */
        const val GROWTH = 1.0023f

        /** Weight of a word that the user has not picked, but only left as it was: many don't look */
        const val UNCONFIRMED = 0.5f

        /** What is left of the weight of a word that was undone */
        const val REJECTED = 0.5f

        /** Not much: some also undo what was right, and a clear trace must still win */
        const val RETRY = 1f
        const val MAX_REJECTED = 4

        /** Limits how much a word can gain: by this much times ln(1 + number of uses) */
        const val GAIN = 1f

        /** How many uses it counts for that the user has picked a word */
        const val CONFIRMED_USES = 400f

        /** Fraction of base-word weight applied when exact auxiliary keys were not observed */
        const val AUX_BASE_BLEND = 0.25f

        const val MAX_WORDS = 1000
        const val MAX_NEXT = 10000f
    }
}
