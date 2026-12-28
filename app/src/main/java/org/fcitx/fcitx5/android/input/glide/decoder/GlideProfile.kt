/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.ln
import kotlin.math.max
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

    // Some start before the first key and shoot past the last one: distance in the direction of movement,
    // in addition to the above
    private val alongStart = Average(0f, ALONG_PRIOR, ALONG_MEMORY, MAX_STEP)
    private val alongEnd = Average(0f, ALONG_PRIOR, ALONG_MEMORY, MAX_STEP)

    /** How far a thumb falls short of far keys, in addition to the above. See [GlideReach] */
    private val farPull = Average(0f, PULL_PRIOR, PULL_MEMORY, MAX_PULL_STEP)

    /** Mean square error of the user compared with that of an average person */
    private val variance = Average(1f, VARIANCE_PRIOR, VARIANCE_MEMORY, MAX_VARIANCE_STEP)

    /** Share of traces that end with auxiliary letters */
    private val auxRate = Average(AUX_RATE, AUX_PRIOR, AUX_MEMORY, 1f)

    /** How people show that they mean a key twice: share of the repeated keys that the finger left and came back to,
     *  and of those where it only rested */
    private val moves = Average(MOVE_RATE, REPEAT_PRIOR, REPEAT_MEMORY, 1f)
    private val rests = Average(REST_RATE, REPEAT_PRIOR, REPEAT_MEMORY, 1f)

    private val trace by lazy { GlideTrace() }
    private val matcher by lazy { GlideMatcher(GlideParameters()) }
    private val thumbMatcher by lazy { GlideMatcher(GlideParameters.forThumb()) }
    private val letters by lazy { ByteArray(GlideSearch.MAX_LETTERS) }

    internal fun offsetX(role: Int, letter: Int) = roleX[role].value + keyX[letter].value

    internal fun offsetY(role: Int, letter: Int) = roleY[role].value + keyY[letter].value

    internal val startAlong get() = alongStart.value
    internal val endAlong get() = alongEnd.value

    internal val pull get() = farPull.value

    /** Blended thumb pull starting from [GlideParameters.DEFAULT_THUMB_PULL] before [farPull] accumulates observations */
    internal val effectiveThumbPull: Float
        get() = (GlideParameters.DEFAULT_THUMB_PULL * COLD_THUMB_PULL_PRIOR + farPull.value * farPull.weight) /
                (COLD_THUMB_PULL_PRIOR + farPull.weight)

    /** ln of the size of the errors compared with an average person */
    internal val lnScale get() = (ln(variance.value) / 2).coerceIn(-MAX_LN_SCALE, MAX_LN_SCALE)

    /** Additional cost of auxiliary letters: positive for people who don't use them, negative for those who often do */
    internal val auxCost get() = (logit(AUX_RATE) - logit(auxRate.value)).coerceIn(MIN_AUX_COST, MAX_AUX_COST)

    // Shares of the repeated keys, limited so that the user can always change this habit
    internal val moveRate get() = moves.value.coerceIn(MIN_RATE, MAX_RATE)
    internal val restRate get() = rests.value.coerceIn(MIN_RATE, MAX_RATE)

    /**
     * Learns from a trace whose [keys] (see [GlideResult.keys]) were accepted.
     * @param confirmed the user has picked them from the alternatives
     * @param probability of the result as [GlideResult.probability], doubtful results are ignored unless [confirmed]
     * @param thumb as [GlideDecoder.thumb] when the trace was decoded
     * @param auxEnabled whether auxiliary codes were enabled when the trace was decoded
     */
    fun observe(
        path: GlidePath, layout: GlideLayout, keys: String, confirmed: Boolean, probability: Float,
        thumb: GlideThumb? = null, auxEnabled: Boolean = true
    ) {
        val weight = if (confirmed) 1f else probability
        if (!(weight >= MIN_PROBABILITY) || keys.isEmpty() || keys.length > letters.size) return
        for (i in keys.indices) {
            val letter = keys[i].lowercaseChar() - 'a'
            if (letter !in 0 until GlideModel.LETTERS) return
            letters[i] = letter.toByte()
        }
        val activePull = if (thumb != null) effectiveThumbPull else 0f
        if (!trace.load(path, layout, thumb, activePull)) return
        // use the same parameter set as decoding so thumb traces don't inflate variance against finger parameters
        val activeMatcher = if (thumb != null) thumbMatcher else matcher
        activeMatcher.load(trace, this)
        if (activeMatcher.cost(letters, keys.length) == Float.MAX_VALUE) return
        // a trace that is far from these keys has other reasons than habits
        val error = activeMatcher.meanSquareError
        if (error > MAX_ERROR) return
        for (k in 0 until activeMatcher.keyCount) {
            val letter = activeMatcher.key(k)
            val role = activeMatcher.role(k)
            // a trace around a single key would never have been one if the finger had not moved
            if (activeMatcher.isRepeated(k) && activeMatcher.key(0) != activeMatcher.key(1)) {
                moves.add(if (activeMatcher.hasMoved(k)) 1f else 0f, weight)
                rests.add(if (activeMatcher.hasRested(k)) 1f else 0f, weight)
            }
            var dx = trace.x[activeMatcher.point(k)] - trace.keyX[letter] - trace.reach.shiftX[letter]
            var dy = trace.y[activeMatcher.point(k)] - trace.keyY[letter] - trace.reach.shiftY[letter]
            if (role == MIDDLE) {
                dx -= activeMatcher.cornerShiftX(k)
                dy -= activeMatcher.cornerShiftY(k)
            }
            learnPull(activeMatcher, k, dx, dy, weight)
            if (role != MIDDLE) {
                val along = if (role == START) alongStart else alongEnd
                val next = if (role == START) 1 else k
                val ux = activeMatcher.directionX(next)
                val uy = activeMatcher.directionY(next)
                // there's no direction if it's always the same key
                if (ux != 0f || uy != 0f) {
                    along.add((dx - offsetX(role, letter)) * ux + (dy - offsetY(role, letter)) * uy, weight)
                }
                dx -= along.value * ux
                dy -= along.value * uy
            }
            // keys in the middle are only useful across the direction of the movement, but on average that's enough
            keyX[letter].add(dx - roleX[role].value, weight)
            keyY[letter].add(dy - roleY[role].value, weight)
            val share = if (role == MIDDLE) weight / (activeMatcher.keyCount - 2) else weight
            roleX[role].add(dx - keyX[letter].value, share)
            roleY[role].add(dy - keyY[letter].value, share)
        }
        variance.add(error / TYPICAL_ERROR, weight)
        if (auxEnabled) auxRate.add(if (keys.any { it in 'A'..'Z' }) 1f else 0f, weight)
        if (count < Int.MAX_VALUE) count++
    }

    /** @param dx distance of the finger from the place where it was expected with the current [effectiveThumbPull] */
    private fun learnPull(activeMatcher: GlideMatcher, k: Int, dx: Float, dy: Float, weight: Float) {
        val letter = activeMatcher.key(k)
        val x = trace.reach.pullX[letter]
        val y = trace.reach.pullY[letter]
        val role = activeMatcher.role(k)
        val along = if (role == START) startAlong else if (role == END) endAlong else 0f
        val next = if (role == START) 1 else k
        val ux = activeMatcher.directionX(next)
        val uy = activeMatcher.directionY(next)
        // where the finger just passes a key, it can't be seen what it aimed at in the direction of movement
        val hidden = activeMatcher.pass(k) * (x * ux + y * uy)
        val visibleX = x - hidden * ux
        val visibleY = y - hidden * uy
        val evidence = visibleX * x + visibleY * y
        if (evidence < MIN_PULL * MIN_PULL) return
        val ex = dx - offsetX(role, letter) - along * ux
        val ey = dy - offsetY(role, letter) - along * uy
        farPull.add(effectiveThumbPull + (visibleX * ex + visibleY * ey) / evidence, weight * evidence)
    }

    private fun averages() = listOf(*roleX, *roleY, *keyX, *keyY, variance, alongStart, alongEnd)

    /** Those with small numbers, which are stored more precisely */
    private fun fineAverages() = listOf(auxRate, farPull, moves, rests)

    /**
     * A copy to start with for the thumb of the hand that holds the phone, whose habits are learned separately
     * from then on
     */
    fun forThumb(): GlideProfile = decode(encode()).also { it.count = 0 }

    /** One line of text for [decode] */
    fun encode(): String {
        fun numbers(averages: List<Average>, scale: Float) =
            averages.flatMap { listOf((it.value * scale).roundToInt(), (it.weight * SCALE).roundToInt()) }
        val all = listOf(VERSION, count) + numbers(averages(), SCALE) + numbers(fineAverages(), FINE_SCALE)
        return all.joinToString(",")
    }

    companion object {
        internal const val START = 0
        internal const val MIDDLE = 1
        internal const val END = 2
        private const val ROLES = 3

        // How many observations the average person counts for, and how many are remembered
        private const val ROLE_PRIOR = 12f
        private const val ROLE_MEMORY = 30f
        private const val KEY_PRIOR = 40f
        private const val KEY_MEMORY = 100f
        private const val ALONG_PRIOR = 25f
        private const val ALONG_MEMORY = 60f
        // here an observation counts as the square of the shift by a pull of 1, in key widths
        private const val PULL_PRIOR = 3.5f
        private const val PULL_MEMORY = 250f
        private const val COLD_THUMB_PULL_PRIOR = 2.0f
        private const val VARIANCE_PRIOR = 40f
        private const val VARIANCE_MEMORY = 100f

        /** in key widths */
        private const val MAX_STEP = 0.5f
        private const val MAX_VARIANCE_STEP = 2f
        private const val MAX_PULL_STEP = 0.5f

        /** Keys that a pull of 1 shifts by less say nothing about it, in key widths */
        private const val MIN_PULL = 0.1f

        private const val MIN_PROBABILITY = 0.5f

        /** Mean of [GlideMatcher.meanSquareError] of right results, and limit for traces to learn from */
        private const val TYPICAL_ERROR = 1f
        private const val MAX_ERROR = 5f

        private const val MAX_LN_SCALE = 0.22f

        private const val AUX_RATE = 0.045f
        private const val AUX_PRIOR = 25f
        private const val AUX_MEMORY = 120f

        /** No higher, or it would be too hard to begin to use auxiliary letters */
        private const val MAX_AUX_COST = 1.1f
        private const val MIN_AUX_COST = -1.60f

        internal const val MOVE_RATE = 0.22f
        internal const val REST_RATE = 0.2f
        private const val REPEAT_PRIOR = 12f
        private const val REPEAT_MEMORY = 60f
        private const val MIN_RATE = 0.06f
        private const val MAX_RATE = 0.45f

        private fun logit(p: Float) = p.coerceIn(0.001f, 0.999f).let { ln(it / (1 - it)) }

        private const val VERSION = 4
        private const val SCALE = 1000f
        private const val FINE_SCALE = 1000000f
        private const val MAX_VALUE = 5f

        /** @return an empty profile if [text] is damaged or from a newer version */
        fun decode(text: String): GlideProfile {
            val profile = GlideProfile()
            val all = text.split(',').map { it.toIntOrNull() ?: return profile }
            if (all[0] !in 1..VERSION) return profile
            // version 1 has neither the last two averages nor the fine ones, version 2 of the latter only the share of
            // auxiliary letters, version 3 not the habits at repeated keys
            val averages = profile.averages().dropLast(if (all[0] == 1) 2 else 0)
            val fine = profile.fineAverages().take(arrayOf(0, 1, 2, 4)[all[0] - 1])
            if (all.size != 2 + 2 * (averages.size + fine.size) || all[1] < 0) return profile
            val values = (averages + fine).mapIndexed { i, average ->
                val value = all[2 + 2 * i] / (if (i < averages.size) SCALE else FINE_SCALE)
                val isRate = i >= averages.size && average !== profile.farPull
                val lowest = if (isRate || average === profile.variance) 0f else -MAX_VALUE
                val highest = if (isRate) 1f else MAX_VALUE
                if (value !in lowest..highest || all[3 + 2 * i] < 0) return profile
                value
            }
            if (values[averages.indexOf(profile.variance)] == 0f) return profile
            profile.count = all[1]
            (averages + fine).forEachIndexed { i, average ->
                average.value = values[i]
                // an older version may have remembered more
                average.weight = min(all[3 + 2 * i] / SCALE, average.memory)
            }
            return profile
        }
    }
}
