/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What is known about the finger of the user: where it touches compared to the centers of the keys, and how much
 * this varies. Only a few averages (in key widths), no words or traces.
 *
 * All averages start at the values for an average person, follow new observations with limited steps, and
 * forget old ones, so that a few wrong ones or another person do no lasting harm.
 *
 * Not thread safe, use it from the thread of the decoder.
 */
class GlideProfile {
    /** Number of traces learned from */
    var count = 0
        private set

    /** An average, and the number of observations it is based on */
    private class Average(val prior: Float, val priorWeight: Float, val memory: Float, val maxStep: Float) {
        var value = prior
        var weight = 0f

        fun add(observation: Float, weight: Float) {
            val step = (observation - value).coerceIn(-maxStep, maxStep)
            this.weight = min(this.weight + weight, memory)
            // the prior counts like observations, it loses its influence like the other old ones
            value += step * weight / (priorWeight + this.weight)
        }
    }

    // Distance from the center of the key, for the first, the last and the other keys of a trace
    private val roleX = Array(ROLES) { Average(0f, ROLE_PRIOR, ROLE_MEMORY, MAX_STEP) }
    private val roleY = Array(ROLES) { Average(GlideParameters.TOUCH_OFFSET, ROLE_PRIOR, ROLE_MEMORY, MAX_STEP) }

    // The same for each key, in addition to the above
    private val keyX = Array(GlideModel.LETTERS) { Average(0f, KEY_PRIOR, KEY_MEMORY, MAX_STEP) }
    private val keyY = Array(GlideModel.LETTERS) { Average(0f, KEY_PRIOR, KEY_MEMORY, MAX_STEP) }

    /** Mean square error of the user compared with that of an average person */
    private val variance = Average(1f, VARIANCE_PRIOR, VARIANCE_MEMORY, MAX_VARIANCE_STEP)

    private val trace by lazy { GlideTrace() }
    private val matcher by lazy { GlideMatcher(GlideParameters()) }
    private val letters by lazy { ByteArray(GlideSearch.MAX_LETTERS) }

    internal fun offsetX(role: Int, letter: Int) = roleX[role].value + keyX[letter].value

    internal fun offsetY(role: Int, letter: Int) = roleY[role].value + keyY[letter].value

    /** ln of the size of the errors compared with an average person */
    internal val lnScale get() = (ln(variance.value) / 2).coerceIn(-MAX_LN_SCALE, MAX_LN_SCALE)

    /**
     * Learns from a trace whose [keys] (see [GlideResult.keys]) were accepted.
     * @param confirmed the user has picked them from the alternatives
     * @param probability of the result as [GlideResult.probability], doubtful results are ignored unless [confirmed]
     */
    fun observe(path: GlidePath, layout: GlideLayout, keys: String, confirmed: Boolean, probability: Float) {
        val weight = if (confirmed) 1f else probability
        if (!(weight >= MIN_PROBABILITY) || keys.isEmpty() || keys.length > letters.size) return
        for (i in keys.indices) {
            val letter = keys[i].lowercaseChar() - 'a'
            if (letter !in 0 until GlideModel.LETTERS) return
            letters[i] = letter.toByte()
        }
        if (!trace.load(path, layout)) return
        matcher.load(trace, this)
        if (matcher.cost(letters, keys.length) == Float.MAX_VALUE) return
        // a trace that is far from these keys has other reasons than habits
        val error = matcher.meanSquareError
        if (error > MAX_ERROR) return
        for (k in 0 until matcher.keyCount) {
            val letter = matcher.key(k)
            val role = matcher.role(k)
            val dx = trace.x[matcher.point(k)] - trace.keyX[letter]
            val dy = trace.y[matcher.point(k)] - trace.keyY[letter]
            // keys in the middle are only useful across the direction of the movement, but on average that's enough
            keyX[letter].add(dx - roleX[role].value, weight)
            keyY[letter].add(dy - roleY[role].value, weight)
            val share = if (role == MIDDLE) weight / (matcher.keyCount - 2) else weight
            roleX[role].add(dx - keyX[letter].value, share)
            roleY[role].add(dy - keyY[letter].value, share)
        }
        variance.add(error / TYPICAL_ERROR, weight)
        if (count < Int.MAX_VALUE) count++
    }

    private fun averages() = listOf(*roleX, *roleY, *keyX, *keyY, variance)

    /** One line of text for [decode] */
    fun encode(): String {
        val numbers = averages().flatMap { listOf((it.value * SCALE).roundToInt(), (it.weight * SCALE).roundToInt()) }
        return (listOf(VERSION, count) + numbers).joinToString(",")
    }

    companion object {
        internal const val START = 0
        internal const val MIDDLE = 1
        internal const val END = 2
        private const val ROLES = 3

        // How many observations the average person counts for, and how many are remembered
        private const val ROLE_PRIOR = 12f
        private const val ROLE_MEMORY = 60f
        private const val KEY_PRIOR = 40f
        private const val KEY_MEMORY = 100f
        private const val VARIANCE_PRIOR = 40f
        private const val VARIANCE_MEMORY = 100f

        /** in key widths */
        private const val MAX_STEP = 0.5f
        private const val MAX_VARIANCE_STEP = 2f

        private const val MIN_PROBABILITY = 0.5f

        /** Mean of [GlideMatcher.meanSquareError] of right results, and limit for traces to learn from */
        private const val TYPICAL_ERROR = 1f
        private const val MAX_ERROR = 5f

        private const val MAX_LN_SCALE = 0.3f

        private const val VERSION = 1
        private const val SCALE = 1000f
        private const val MAX_VALUE = 5f

        /** @return an empty profile if [text] is damaged or from another version */
        fun decode(text: String): GlideProfile {
            val profile = GlideProfile()
            val averages = profile.averages()
            val numbers = text.split(',').map { it.toIntOrNull() ?: return profile }
            if (numbers.size != 2 + 2 * averages.size || numbers[0] != VERSION || numbers[1] < 0) return profile
            val isValid = averages.indices.all {
                numbers[2 + 2 * it] / SCALE in -MAX_VALUE..MAX_VALUE &&
                        numbers[3 + 2 * it] / SCALE in 0f..averages[it].memory
            }
            if (!isValid || numbers[2 * averages.size] <= 0) return profile
            profile.count = numbers[1]
            averages.forEachIndexed { i, average ->
                average.value = numbers[2 + 2 * i] / SCALE
                average.weight = numbers[3 + 2 * i] / SCALE
            }
            return profile
        }
    }
}
