/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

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
    @JvmField var stayCost = 1.2f

    /** Expected cost of every further letter, to compare hypotheses at different places of the trace */
    @JvmField var letterCost = 1f

    /** Weight of the language costs against those of the trace */
    @JvmField var languageWeight = 0.9446f

    /** Hypotheses per letter, and how much worse than the best one they may be */
    @JvmField var beamSize = 400
    @JvmField var beamWidth = 14f

    // Costs of what people type, also used for the final result

    /** Another word in the same trace, and every syllable but the first of such a word: in running text words are
     *  shorter on average than those that are glided one by one, which the costs in the model stand for */
    @JvmField var nextWordCost = 0.7364f
    @JvmField var nextSyllableCost = 0.3586f

    /** Weights of what the word before says about a word: less than 1 because the grammar says some of it, too */
    @JvmField var pairWeight = 0.7438f
    @JvmField var otherPairWeight = 0.7f

    /** Weight of whether a word is one that people stop at, for traces with several words. Not more, because people
     *  also stop in the middle of what they say: 我在 */
    @JvmField var endWeight = 0.35f

    /** Weight of [GlideModel.bigramCost] for words that are not known to follow the word before them */
    @JvmField var syllableWeight = 0.2853f

    /** Auxiliary letters after a word with one syllable, after a longer one, and inside a multi-syllable word */
    @JvmField var auxAfterSyllableCost = 2.3554f
    @JvmField var auxAfterWordCost = 2.7699f
    @JvmField var auxInWordCost = 2.3400f

    /** Final cost for v3-verified in-word aux after refunding standalone auxFirstCost/auxScoreCost */
    @JvmField var auxInWordVerifiedCost = 3.8661f

    /** Extra cost for 2-letter vs 1-letter verified in-word aux to prevent stray adjacent keys hijacking 1-letter inline aux */
    @JvmField var auxInWordTwoExtraCost = 0.6411f

    /** The same when there is another word before or after it: who chooses characters that way glides single words */
    @JvmField var auxInPhraseCost = 0.9541f

    /** Surcharge when word-final aux is immediately followed by another word in the same trace */
    @JvmField var auxBeforeNextWordCost = 0.9914f

    /** Extra surcharge when a 1-syllable 1-aux word immediately precedes another word in the same trace */
    @JvmField var auxOneBeforeNextWordExtra = 0.5546f

    /** Surcharge when an inline-aux word appears inside a multi-word sentence */
    @JvmField var auxInWordPhraseCost = -0.2254f

    /** Bigram bridge bonus weight, cap, and explicit-aux relief across multi-word boundaries */
    @JvmField var compoundBridgeWeight = 0.4620f
    @JvmField var compoundBridgeCap = 1.3549f
    @JvmField var compoundAuxRelief = 1.6452f

    /** Only the first auxiliary letter, or both */
    @JvmField var auxOneLetterCost = -0.0623f
    @JvmField var auxTwoLettersCost = 0.00f

    /** Discounts for 2-letter auxiliary codes that cannot form a valid syllable or collide with a word */
    @JvmField var auxNonSyllableDiscount = 0.1802f
    @JvmField var auxNonWordDiscount = 0.4044f

    /** Fallback cost for non-primary in-word aux on v1/v2 models without a word homophone table */
    @JvmField var auxNonPrimaryWordCost = 1.80f

    /** Discount on [auxAfterWordCost] when word-final aux matches a real v3 dictionary homophone */
    @JvmField var auxVerifiedWordDiscount = 0.50f

    /** Weight of how much rarer a word is than its most frequent homophone, if auxiliary letters ask for it */
    @JvmField var wordAuxDeltaScale = 0.6886f

    /**
     * What a rest of the finger on the last key before auxiliary letters is worth, and the time in ms from which on
     * it counts at all or completely. Real people rest without such an intention, too: longer than the first time at
     * 3 to 12 % of the keys in the middle of a trace, longer than the second one at about 1 %.
     */
    @JvmField var auxRestWeight = 3.8242f
    @JvmField var searchAuxRestWeight = 3.1397f
    @JvmField var auxRestTime = 191.7431f
    @JvmField var auxLongRestTime = 391.4770f
    @JvmField var auxRepeatedEndRestTime = 285f
    @JvmField var auxRepeatedEndLongRestTime = 435f
    @JvmField var auxEchoEndRestTime = 110f
    @JvmField var auxEchoEndLongRestTime = 225f
    @JvmField var auxEchoEndRestWeight = 3.6049f

    /** Extra credit for echo 1-aux end key with clear circle/out-and-back return */
    @JvmField var auxEchoEndMoveBonus = 2.10f

    /** End-dwell and move/circle credits for double-letter 2-aux like dcZZ/hcKK */
    @JvmField var doubleAuxEndRestWeight = 1.85f
    @JvmField var doubleAuxEndMoveBonus = 1.85f

    /** Firewall penalty for interior collinear pass-through aux followed by non-aux without pre-aux pause */
    @JvmField var auxCollinearPassCost = 2.3260f

    /** Firewall penalty for echo-next in-word aux like xtXxi without pre-aux pause, repeat move, or clear repeat dwell */
    @JvmField var auxEchoNextNoRepeatCost = 1.3322f

    /** Completing the syllable that was started before the trace, or leaving it alone */
    @JvmField var completePendingCost = 0.4f
    @JvmField var ignorePendingCost = 1.88f

    // GlideMatcher: the detailed comparison of the best candidates with the trace

    /** Number of candidates */
    @JvmField var matchCount = 64

    /** Standard deviation of the distance to the first, the last and the other keys, for an average trace */
    @JvmField var matchStartSigma = 0.185f
    @JvmField var matchEndSigma = 0.216f
    @JvmField var matchViaSigma = 0.178f

    /** How fast the deviation grows with the distance of the keys (its ln(1 + key widths)) */
    @JvmField var distanceGrowth = 0.112f

    /** How much larger the variance is along the movement: at the start, at the end, and where the finger turns back */
    @JvmField var matchStartStretch = 0.344f
    @JvmField var matchEndStretch = 0.957f
    @JvmField var matchTurnStretch = 2.28f

    /** How far the finger goes beyond a key before it turns back, and how much it cuts inside an oblique corner */
    @JvmField var turnOvershoot = 0.052f
    @JvmField var cornerCut = 0.095f

    /** People touch a bit beside the center of the keys: variation of this offset from trace to trace */
    @JvmField var offsetSigma = 0.136f

    /** Prior standard deviation of residual thumb pull deltaPull in one-handed thumb marginalization */
    @JvmField var pullPriorSigma = 0.20f

    /** The scale of all errors of a trace is between these two, for a trace at average speed */
    @JvmField var carefulScale = 0.662f
    @JvmField var sloppyScale = 1.25f

    /** Fast traces are less accurate: the scale is proportional to this power of the speed */
    @JvmField var speedExponent = 0.194f

    /** See [bendSigma] */
    @JvmField var matchBendSigma = 0.284f

    /** Number of independent errors that a bend between two keys stands for */
    @JvmField var bendFreedom = 0.025f

    /** A key without slow-down: on a straight line, and in a corner */
    @JvmField var matchPassCost = 2.87f
    @JvmField var matchTurnCost = 1.23f

    /** See [stopCost] */
    @JvmField var matchStopCost = 4.58f

    /** Cost of every key in between. Makes up for the other terms, so it may be negative */
    @JvmField var matchKeyOffset = -2.42f

    /** Cost of a repeated key */
    @JvmField var matchStayCost = 0.3f

    /**
     * Some people (see [GlideProfile.restRate]) stay longer on a key they mean twice. How much more likely it is then
     * is the time at the key, relative to [normalDwell], to the power of [dwellWeight], up to [maxDwellOdds] (ln)
     */
    @JvmField var dwellWeight = 3.4f
    @JvmField var maxDwellOdds = 3.5f

    /**
     * Others draw a small circle there or go somewhere and back ([GlideProfile.moveRate]). How much more likely that
     * is on a key they mean twice (ln): by how much the finger turned, up to a limit, and what's on top if the way was
     * really round. More so at the ends of a trace, where there's no corner
     */
    @JvmField var circleTurnWeight = 0.7f
    @JvmField var circleOffset = -1.4f
    @JvmField var maxCircleTurnOdds = 2.6f
    @JvmField var endCircleTurnWeight = 4f
    @JvmField var endCircleOffset = 1f
    @JvmField var maxEndCircleTurnOdds = 3.3f
    @JvmField var roundOdds = 4.7f
    @JvmField var onlyRoundOdds = 2.4f
    @JvmField var endRoundOdds = 3.2f
    @JvmField var onlyEndRoundOdds = 3.9f

    /** What more than one round or a clearly longer dwell is worth if a key is hit three times */
    @JvmField var secondRoundEvidence = 2.5f
    @JvmField var secondDwellEvidence = 2.45f

    /**
     * Cost of leaving a repeated key and coming back, in a circle or just out and back, and how close (standard
     * deviation) the finger comes to the point where it left
     */
    @JvmField var circleCost = 0.6f
    @JvmField var excursionCost = 0.4f
    @JvmField var returnSigma = 0.3f

    /** The same if the finger never went farther than that from the only key of the trace */
    @JvmField var onlyKeyMoveCost = 0.5f

    /** What it costs if the finger did not turn back sharply on its way, credit for sharp return, and dwell weight */
    @JvmField var noReturnCost = 0.7f
    @JvmField var returnTurnWeight = 1.15f
    @JvmField var excursionDwellWeight = 1.2f
    @JvmField var maxExcursionDwell = 1.2f

    /** An auxiliary letter doesn't need a circle or the like to hit the key of the letter before it */
    @JvmField var auxMoveCost = 3.0f

    /** Time at a key that is not repeated (ln, relative to the pace of the trace): where the finger turns back,
     *  and how much it differs at the start, at the end and on a straight line */
    @JvmField var normalDwell = 0.80f
    @JvmField var normalDwellStart = -0.75f
    @JvmField var normalDwellEnd = -0.25f
    @JvmField var normalDwellStraight = -0.22f

    /** Weight of the language costs against those of the trace */
    @JvmField var matchLanguageWeight = 0.7206f

    /** Divides costs before they are turned into probabilities */
    @JvmField var temperature = 0.7412f

    /**
     * `-ln (P(word | text before it) / P(word))` as a function of the weight in the grammar model, normalized by
     * matched n-gram length (2, 3, 4, 5+ chars), slope, and the cost of a combination that is not in the grammar model
     */
    @JvmField var grammarNeutral2 = 11.9005f
    @JvmField var grammarNeutral3 = 14.4019f
    @JvmField var grammarNeutral4 = 17.1332f
    @JvmField var grammarNeutral5 = 18.0368f
    @JvmField var grammarSlope = 0.4538f
    @JvmField var grammarMissingCost = 1.2223f

    /** How much more likely somebody draws this circle of the trace on a repeated key than elsewhere (ln) */
    fun circleOdds(trace: GlideTrace, circle: Int): Float {
        val turn = trace.circleTurn[circle]
        val round = trace.circleRound[circle]
        return if (trace.isCircleAtEnd(circle)) {
            if (turn <= 0f) onlyEndRoundOdds * round else {
                min(endCircleOffset + endCircleTurnWeight * turn, maxEndCircleTurnOdds) + endRoundOdds * round
            }
        } else {
            if (turn <= 0f) onlyRoundOdds * round else {
                min(circleOffset + circleTurnWeight * turn, maxCircleTurnOdds) + roundOdds * round
            }
        }
    }

    /**
     * Somebody who draws two circles or goes there and back twice may well mean three hits
     * @param turned total change of direction meanwhile
     */
    fun roundEvidence(turned: Float) = if (turned > SECOND_ROUND) secondRoundEvidence else 0f

    /** Extra dwell evidence when a key is hit three or more times by resting long instead of drawing two rounds */
    fun secondDwellEvidence(trace: GlideTrace, point: Int, normalDwell: Float): Float {
        val excess = trace.dwell[point] - normalDwell - SECOND_DWELL_START
        return if (excess > 0f) secondDwellEvidence * (excess / SECOND_DWELL_START).coerceIn(0f, 1f) else 0f
    }

    /**
     * How much more likely a key is hit twice than once at a point of the trace (ln), if the finger did not leave it
     * @param normalDwell see [normalDwell]
     */
    fun repeatEvidence(trace: GlideTrace, point: Int, normalDwell: Float, profile: GlideProfile?): Float {
        val restRate = profile?.restRate ?: GlideProfile.REST_RATE
        val moveRate = profile?.moveRate ?: GlideProfile.MOVE_RATE
        val restOdds = (dwellWeight * (trace.dwell[point] - normalDwell)).coerceIn(-maxDwellOdds, maxDwellOdds)
        val circle = trace.circleAt(point)
        return ln(1 - restRate - moveRate + restRate * exp(restOdds) +
                if (circle >= 0) moveRate * exp(circleOdds(trace, circle)) else 0f)
    }

    /**
     * Cost of leaving a repeated key and coming back to it
     * @param circle where that is in the trace, -1 if it's no circle
     * @param turned total change of direction on the way
     * @param dwell time around the key compared with the usual one, see [GlideTrace.dwell]
     */
    fun moveCost(trace: GlideTrace, circle: Int, turned: Float, dwell: Float, profile: GlideProfile?): Float {
        var cost = excursionCost + noReturnCost * max(1 - turned / CLEAR_RETURN, 0f) -
                excursionDwellWeight * dwell.coerceIn(-maxExcursionDwell, maxExcursionDwell)
        if (circle < 0 && turned > 0.75f * CLEAR_RETURN) {
            cost -= returnTurnWeight * ((turned - 0.75f * CLEAR_RETURN) / (0.65f * CLEAR_RETURN)).coerceIn(0f, 1f)
        }
        if (circle >= 0) cost = min(cost, circleCost - circleOdds(trace, circle))
        return cost - ln(profile?.moveRate ?: GlideProfile.MOVE_RATE)
    }

    companion object {
        /** People touch a bit below the center of the keys, on average */
        const val TOUCH_OFFSET = 0.08f

        /** Cold-start thumb shortfall pull prior when one-handed thumb mode is active */
        const val DEFAULT_THUMB_PULL = 0.14f

        /** The finger turns by more than this in total if it makes more than one round or way back, in radians */
        private const val SECOND_ROUND = 7.5f

        /** Minimum extra dwell above [normalDwell] (ln) before triple-repeat dwell evidence begins */
        internal const val SECOND_DWELL_START = 0.85f

        /** Somebody who goes back to where he came from turns by this much at least, in radians */
        internal const val CLEAR_RETURN = 2.4f

        /**
         * For the thumb of the hand that holds the phone. Fitted to strokes of 203 people who swiped that way ("How We
         * Swipe" by Leiva et al., MIT license) together with the traces for the other parameters: the accuracy varies
         * more from trace to trace, depends less on the speed, and a bend says less. There's nothing about the position
         * of the keys, on average these thumbs didn't miss those at the far side in another way. What's special about a
         * person is in [GlideProfile].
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
