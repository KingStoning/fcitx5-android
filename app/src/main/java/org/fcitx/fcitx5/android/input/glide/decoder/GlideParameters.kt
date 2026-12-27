/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

/**
 * Numbers that decide which key sequence fits a trace best. Lengths are in key widths, costs in nats
 * (negative log likelihoods). Fitted to simulated traces and pieces of real ones, so that the probability of
 * the right keys is as high as possible. Variable, so that this can be done again.
 */
internal class GlideParameters {

    // GlideAnchors and GlideSearch: a rough model that finds all candidates that are worth a closer look

    /** Standard deviation of the distance from the start to the first key, the end to the last one, others */
    @JvmField var startSigma = 0.28f
    @JvmField var endSigma = 0.38f
    @JvmField var viaSigma = 0.32f

    /** Limits the cost of a key that is missed by far */
    @JvmField var outlierCost = 11.2f

    /** Deviation of the trace from a straight line between two keys, and its growth with their distance */
    @JvmField var bendSigma = 0.76f
    @JvmField var bendSigmaPerWidth = 0.04f

    /** How fast the evidence of such a deviation grows with the length of the trace between the keys */
    @JvmField var searchBendWeight = 0.62f

    /** Cost of a clear stop of the finger that no key explains */
    @JvmField var stopCost = 3f

    /** Cost of a key in between without any sign that it was meant: no corner and no slow-down */
    @JvmField var passCost = 1.5f

    /** Cost of a key that is hit twice in a row */
    @JvmField var stayCost = 1.71f

    /** Expected cost of every further letter, to compare hypotheses at different places of the trace */
    @JvmField var letterCost = 1f

    /** Weight of the language costs against those of the trace */
    @JvmField var languageWeight = 1f

    /** Hypotheses per letter, and how much worse than the best one they may be */
    @JvmField var beamSize = 400
    @JvmField var beamWidth = 14f

    // Costs of what people type, also used for the final result

    /** Another word in the same trace */
    @JvmField var nextWordCost = 2f

    /** Auxiliary letters after a word with one syllable, and after a longer one */
    @JvmField var auxAfterSyllableCost = 3.2f
    @JvmField var auxAfterWordCost = 5f

    /** Only the first auxiliary letter, or both */
    @JvmField var auxOneLetterCost = 0.7f
    @JvmField var auxTwoLettersCost = 0.56f

    /**
     * What a rest of the finger on the last key before auxiliary letters is worth, and the time in ms from which on
     * it counts at all or completely. Real people rest without such an intention, too: longer than the first time at
     * 3 to 12 % of the keys in the middle of a trace, longer than the second one at about 1 %.
     */
    @JvmField var auxRestWeight = 3f
    @JvmField var auxRestTime = 200f
    @JvmField var auxLongRestTime = 400f

    /** Completing the syllable that was started before the trace, or leaving it alone */
    @JvmField var completePendingCost = 0.4f
    @JvmField var ignorePendingCost = 1.88f

    // GlideMatcher: the detailed comparison of the best candidates with the trace

    /** Number of candidates */
    @JvmField var matchCount = 64

    /** Standard deviation of the distance to the first, the last and the other keys, for an average trace */
    @JvmField var matchStartSigma = 0.181f
    @JvmField var matchEndSigma = 0.216f
    @JvmField var matchViaSigma = 0.168f

    /** How fast the deviation grows with the distance of the keys (its ln(1 + key widths)) */
    @JvmField var distanceGrowth = 0.135f

    /** How much larger the variance is along the movement: at the start, at the end, and where the finger turns back */
    @JvmField var matchStartStretch = 0.344f
    @JvmField var matchEndStretch = 0.925f
    @JvmField var matchTurnStretch = 2.001f

    /** How far the finger goes beyond a key before it turns back */
    @JvmField var turnOvershoot = 0.052f

    /** People touch a bit beside the center of the keys: variation of this offset from trace to trace */
    @JvmField var offsetSigma = 0.113f

    /** The scale of all errors of a trace is between these two, for a trace at average speed */
    @JvmField var carefulScale = 0.777f
    @JvmField var sloppyScale = 1.172f

    /** Fast traces are less accurate: the scale is proportional to this power of the speed */
    @JvmField var speedExponent = 0.286f

    /** See [bendSigma] */
    @JvmField var matchBendSigma = 0.254f

    /** Number of independent errors that a bend between two keys stands for */
    @JvmField var bendFreedom = 0.185f

    /** A key without slow-down: on a straight line, and in a corner */
    @JvmField var matchPassCost = 2.639f
    @JvmField var matchTurnCost = 1.188f

    /** See [stopCost] */
    @JvmField var matchStopCost = 4.647f

    /** Cost of every key in between. Makes up for the other terms, so it may be negative */
    @JvmField var matchKeyOffset = -2.272f

    /**
     * Repeated keys. Only some people stay longer there, a share of [dwellShare]. The odds that somebody does so
     * are the time at the key, relative to [normalDwell], to the power of [dwellWeight]
     */
    @JvmField var matchStayCost = 0.308f
    @JvmField var dwellShare = 0.158f
    @JvmField var dwellWeight = 2.843f

    /** Time at a key that is not repeated (ln, relative to the pace of the trace): where the finger turns back,
     *  and how much it differs at the start, at the end and on a straight line */
    @JvmField var normalDwell = 0.311f
    @JvmField var normalDwellStart = -0.385f
    @JvmField var normalDwellEnd = -0.32f
    @JvmField var normalDwellStraight = -0.201f

    /** Weight of the language costs against those of the trace */
    @JvmField var matchLanguageWeight = 0.8f

    /** Divides costs before they are turned into probabilities */
    @JvmField var temperature = 0.97f

    /**
     * `-ln (P(word | text before it) / P(word))` as a function of the weight in the grammar model, fitted to film
     * subtitles: weight that says nothing, slope, and the cost of a combination that is not in the grammar model
     */
    @JvmField var grammarNeutral = 15.2f
    @JvmField var grammarSlope = 0.19f
    @JvmField var grammarMissingCost = 0.78f

    companion object {
        /** People touch a bit below the center of the keys, on average */
        const val TOUCH_OFFSET = 0.08f

        /**
         * For the thumb of the hand that holds the phone. Fitted to strokes of 203 people who swiped that way ("How We
         * Swipe" by Leiva et al., MIT license) together with the traces for the other parameters: the accuracy varies
         * more from trace to trace, depends less on the speed, and a bend says less. There's nothing about the position of the keys, on average these
         * thumbs didn't miss those at the far side in another way. What's special about a person is in [GlideProfile].
         */
        fun forThumb() = GlideParameters().apply {
            carefulScale = 0.69f
            sloppyScale = 1.5f
            speedExponent = 0.138f
            matchBendSigma = 0.3f
            bendFreedom = 0.02f
            matchTurnCost = 0.84f
        }
    }
}
