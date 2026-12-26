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
    @JvmField var auxAfterSyllableCost = 2.8f
    @JvmField var auxAfterWordCost = 5.62f

    /** Only the first auxiliary letter, or both */
    @JvmField var auxOneLetterCost = 0.7f
    @JvmField var auxTwoLettersCost = 0.56f

    /** Completing the syllable that was started before the trace, or leaving it alone */
    @JvmField var completePendingCost = 0.4f
    @JvmField var ignorePendingCost = 1.88f

    // GlideMatcher: the detailed comparison of the best candidates with the trace

    /** Number of candidates */
    @JvmField var matchCount = 64

    /** Standard deviation of the distance to the first, the last and the other keys, for an average trace */
    @JvmField var matchStartSigma = 0.2f
    @JvmField var matchEndSigma = 0.23f
    @JvmField var matchViaSigma = 0.21f

    /** How much larger the variance is along the movement: at the end, and where the finger turns back */
    @JvmField var matchEndStretch = 0.98f
    @JvmField var matchTurnStretch = 1.25f

    /** People touch a bit beside the center of the keys: variation of this offset from trace to trace */
    @JvmField var offsetSigma = 0.12f

    /** The scale of all errors of a trace is between these two */
    @JvmField var carefulScale = 0.72f
    @JvmField var sloppyScale = 1.5f

    /** See [bendSigma], [bendSigmaPerWidth], [searchBendWeight] */
    @JvmField var matchBendSigma = 0.34f
    @JvmField var matchBendSigmaPerWidth = 0.058f
    @JvmField var bendWeightPerWidth = 0.74f

    /** Number of independent errors that a bend between two keys stands for */
    @JvmField var bendFreedom = 0.55f

    /** A key without slow-down: on a straight line, and in a corner */
    @JvmField var matchPassCost = 1.5f
    @JvmField var matchTurnCost = 0.56f

    /** See [stopCost] */
    @JvmField var matchStopCost = 5.48f

    /** Cost of every key in between. Makes up for the other terms, so it may be negative */
    @JvmField var matchKeyOffset = -0.9f

    /** Cost of a repeated key, less if the finger stays longer than usual (ln of the relative time) */
    @JvmField var matchStayCost = 0.15f
    @JvmField var dwellWeight = 0.82f
    @JvmField var normalDwell = 0.37f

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
    }
}
