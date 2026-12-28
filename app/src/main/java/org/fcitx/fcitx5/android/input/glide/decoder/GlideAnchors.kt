/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Places on the trace where a key may have been meant ("anchors"): the start, the end, and wherever the
 * trace comes closest to the key. Also the cost of going from one anchor to another.
 *
 * Anchors are stored per key, [SLOTS] for each: the start, up to [SLOTS] - 2 in between, the end.
 */
internal class GlideAnchors(private val parameters: GlideParameters) {
    /** Point of the trace, or -1 if the slot is not used */
    val point = IntArray(COUNT)

    /** Cost of the distance to the key, and of missing signs that the key was meant */
    val cost = FloatArray(COUNT)

    /** Lowest cost of the rest of the trace after an anchor, whatever the letters are */
    val remaining = FloatArray(COUNT)

    /** Minimum of cost + remaining over used non-start slots of each letter, or [UNREACHABLE] */
    val minCostRemaining = FloatArray(GlideModel.LETTERS)

    /** Cost of the trace between two anchors, index is from * [COUNT] + to */
    val transition = FloatArray(COUNT * COUNT)

    /** Cost of hitting the key of an anchor a second time, and once more after that */
    val stay = FloatArray(COUNT)
    val stayAgain = FloatArray(COUNT)

    /** Conservative rest bonus when auxiliary letters follow an anchor, used during beam search */
    val auxRestBonus = FloatArray(COUNT)

    /** Bit set of the letters with at least one anchor, and of those the trace may start with */
    var letters = 0
        private set
    var startLetters = 0
        private set

    /** Bit set of the used slots of each letter */
    val slots = IntArray(GlideModel.LETTERS)

    private var profile: GlideProfile? = null
    private var invDyScale = 1f

    // used slots in the order of the trace
    private val order = IntArray(COUNT)
    private var used = 0

    fun load(trace: GlideTrace, profile: GlideProfile?) {
        this.profile = profile
        invDyScale = if (trace.aspectY > 1.55f) 1f / (1f + (trace.aspectY - 1.55f) * 0.8f) else 1f
        letters = 0
        startLetters = 0
        used = 0
        point.fill(-1)
        slots.fill(0)
        auxRestBonus.fill(0f)
        for (letter in 0 until GlideModel.LETTERS) findAnchors(trace, letter)
        sortByPoint()
        val logRestRatio = ln(parameters.auxLongRestTime / parameters.auxRestTime)
        val logEndRestRatio = ln(parameters.auxRepeatedEndLongRestTime / parameters.auxRepeatedEndRestTime)
        for (i in 0 until used) {
            val slot = order[i]
            val slotInKey = slot % SLOTS
            val normalDwell = parameters.normalDwell + when (slotInKey) {
                0 -> parameters.normalDwellStart
                SLOTS - 1 -> parameters.normalDwellEnd
                else -> 0f
            }
            val p = point[slot]
            stay[slot] = parameters.stayCost - max(
                parameters.repeatEvidence(trace, p, normalDwell, profile), 0f
            )
            stayAgain[slot] = parameters.stayCost - parameters.roundEvidence(
                max(trace.turnedAround(p), trace.turned(p, trace.nearUntil[p]))
            ) - parameters.secondDwellEvidence(trace, p, normalDwell)
            if (slotInKey < SLOTS - 1 && trace.circleAt(p) < 0) {
                val rest = trace.restNear(p)
                if (slotInKey == 0) {
                    if (rest > parameters.auxRepeatedEndRestTime && logEndRestRatio > 0f) {
                        val restFrac = (ln(rest / parameters.auxRepeatedEndRestTime) / logEndRestRatio).coerceIn(0f, 1f)
                        auxRestBonus[slot] = parameters.searchAuxRestWeight * restFrac
                    }
                } else if (rest > parameters.auxRestTime && logRestRatio > 0f) {
                    val restFrac = (ln(rest / parameters.auxRestTime) / logRestRatio).coerceIn(0f, 1f)
                    auxRestBonus[slot] = parameters.searchAuxRestWeight * restFrac
                }
            }
        }
        fillTransitions(trace)
        fillRemaining()
        for (letter in 0 until GlideModel.LETTERS) {
            var best = UNREACHABLE
            var mask = slots[letter] and 1.inv()
            val base = letter * SLOTS
            while (mask != 0) {
                val t = Integer.numberOfTrailingZeros(mask)
                mask = mask and (mask - 1)
                val v = cost[base + t] + remaining[base + t]
                if (v < best) best = v
            }
            minCostRemaining[letter] = best
        }
    }

    private fun squareDistance(trace: GlideTrace, letter: Int, role: Int, i: Int): Float {
        val dx = trace.x[i] - trace.keyX[letter] - (profile?.offsetX(role, letter) ?: 0f) - trace.reach.shiftX[letter]
        val dy = (trace.y[i] - trace.keyY[letter] -
                (profile?.offsetY(role, letter) ?: GlideParameters.TOUCH_OFFSET) - trace.reach.shiftY[letter]) *
                invDyScale
        return dx * dx + dy * dy
    }

    /** Normal distribution, but now and then a key is missed by far */
    private fun distanceCost(square: Float, sigma: Float) =
        -ln(exp(-square / (2 * sigma * sigma)) + exp(-parameters.outlierCost))

    private fun findAnchors(trace: GlideTrace, letter: Int) {
        val last = trace.size - 1
        val px = trace.reach.pullX[letter]
        val py = trace.reach.pullY[letter]
        val pullMag = if (px != 0f || py != 0f) sqrt(px * px + py * py) else 0f
        val pullSigma = parameters.pullPriorSigma * pullMag
        val pullMargin = min(MAX_PULL_MARGIN, PULL_MARGIN_SCALE * pullMag)
        val maxEndDist = MAX_END_DISTANCE + pullMargin
        val maxDist = MAX_DISTANCE + pullMargin
        val start = squareDistance(trace, letter, GlideProfile.START, 0)
        if (start < maxEndDist * maxEndDist) {
            startLetters = startLetters or (1 shl letter)
            add(letter, 0, 0, distanceCost(start, parameters.startSigma + pullSigma))
        }
        val end = squareDistance(trace, letter, GlideProfile.END, last)
        if (end < maxEndDist * maxEndDist) {
            add(letter, SLOTS - 1, last, distanceCost(end, parameters.endSigma + pullSigma))
        }
        // local minima, separated by places that are clearly further away
        var slot = 1
        var best = 0
        var bestSquare = Float.MAX_VALUE
        var highest = Float.MAX_VALUE
        for (i in 0..last) {
            val square = squareDistance(trace, letter, GlideProfile.MIDDLE, i)
            if (square < bestSquare && (bestSquare < Float.MAX_VALUE || square < highest)) {
                best = i
                bestSquare = square
            } else if (bestSquare < Float.MAX_VALUE && sqrt(square) > sqrt(bestSquare) + PROMINENCE) {
                slot = addBetween(trace, letter, slot, best, bestSquare, maxDist, pullSigma)
                bestSquare = Float.MAX_VALUE
                highest = square
            } else if (bestSquare == Float.MAX_VALUE) {
                highest = max(highest, square)
            }
        }
        if (bestSquare < Float.MAX_VALUE) addBetween(trace, letter, slot, best, bestSquare, maxDist, pullSigma)
    }

    private fun addBetween(
        trace: GlideTrace, letter: Int, slot: Int, i: Int, square: Float, maxDist: Float, pullSigma: Float
    ): Int {
        if (square >= maxDist * maxDist) return slot
        var turn = 0f
        var slowdown = 0f
        for (j in max(i - EVIDENCE_REACH, 0)..min(i + EVIDENCE_REACH, trace.size - 1)) {
            turn = max(turn, trace.turn[j])
            slowdown = max(slowdown, trace.slowdown[j])
        }
        val evidence = min(turn / CLEAR_TURN + slowdown, 1f)
        val cost = distanceCost(square, parameters.viaSigma + pullSigma) + parameters.passCost * (1 - evidence)
        if (slot < SLOTS - 1) {
            add(letter, slot, i, cost)
            return slot + 1
        }
        // no free slot: replace the worst one, keep the order
        val first = letter * SLOTS + 1
        var worst = first
        for (s in first until first + SLOTS - 2) if (this.cost[s] > this.cost[worst]) worst = s
        if (this.cost[worst] > cost) {
            for (s in worst until first + SLOTS - 3) {
                point[s] = point[s + 1]
                this.cost[s] = this.cost[s + 1]
            }
            point[first + SLOTS - 3] = i
            this.cost[first + SLOTS - 3] = cost
        }
        return slot
    }

    private fun add(letter: Int, slot: Int, i: Int, anchorCost: Float) {
        letters = letters or (1 shl letter)
        slots[letter] = slots[letter] or (1 shl slot)
        point[letter * SLOTS + slot] = i
        cost[letter * SLOTS + slot] = anchorCost
    }

    private fun sortByPoint() {
        for (slot in 0 until COUNT) {
            if (point[slot] < 0) continue
            var i = used++
            while (i > 0 && isAfter(order[i - 1], slot)) {
                order[i] = order[i - 1]
                i--
            }
            order[i] = slot
        }
    }

    /** The start comes before and the end after all others at the same point */
    private fun isAfter(a: Int, b: Int) =
        point[a] > point[b] || point[a] == point[b] && rank(a) > rank(b)

    private fun rank(slot: Int) = when (slot % SLOTS) {
        0 -> 0
        SLOTS - 1 -> 2
        else -> 1
    }

    private fun fillTransitions(trace: GlideTrace) {
        var samePointStart = 0
        for (i in 0 until used) {
            val from = order[i]
            if (i > 0 && point[from] != point[order[i - 1]]) samePointStart = i
            val fromRow = from * COUNT
            if (from % SLOTS == SLOTS - 1) {
                for (j in 0 until used) transition[fromRow + order[j]] = UNREACHABLE
                transition[fromRow + from] = parameters.stayCost
                continue
            }
            for (j in 0 until samePointStart) transition[fromRow + order[j]] = UNREACHABLE
            for (j in samePointStart until used) {
                val to = order[j]
                transition[fromRow + to] = when {
                    to == from -> parameters.stayCost
                    to % SLOTS == 0 -> UNREACHABLE
                    else -> transitionCost(trace, from, to)
                }
            }
        }
    }

    private fun transitionCost(trace: GlideTrace, from: Int, to: Int): Float {
        if (from == to) return parameters.stayCost
        val a = point[from]
        val b = point[to]
        if (a > b || to % SLOTS == 0 || from % SLOTS == SLOTS - 1) return UNREACHABLE
        // away from the key and back
        if (from / SLOTS == to / SLOTS && trace.nearUntil[a] >= b) {
            return parameters.stayCost + parameters.excursionCost + 1.5f
        }
        val span = b - a
        if (span < 2) return 0f
        val dx = trace.x[b] - trace.x[a]
        val dy = trace.y[b] - trace.y[a]
        val length = sqrt(dx * dx + dy * dy)
        val sigma = parameters.bendSigma + parameters.bendSigmaPerWidth * length
        val bend = trace.bend(a, b) / (2 * sigma * sigma) * (1 + parameters.searchBendWeight * span * trace.step)
        return if (span > 9) bend + parameters.stopCost * trace.stopsBetween(a, b) else bend
    }

    private fun fillRemaining() {
        for (i in used - 1 downTo 0) {
            val from = order[i]
            if (from % SLOTS == SLOTS - 1) {
                remaining[from] = 0f
                continue
            }
            val fromRow = from * COUNT
            var best = UNREACHABLE
            for (j in i + 1 until used) {
                val to = order[j]
                val value = transition[fromRow + to] + cost[to] + remaining[to] + parameters.letterCost
                if (value < best) best = value
            }
            remaining[from] = best
        }
    }

    companion object {
        /** Anchors per key */
        const val SLOTS = 10
        const val COUNT = GlideModel.LETTERS * SLOTS

        const val UNREACHABLE = 1e6f

        /** in key widths */
        private const val MAX_DISTANCE = 1.6f
        private const val MAX_END_DISTANCE = 2.2f
        private const val PROMINENCE = 0.2f
        private const val PULL_MARGIN_SCALE = 0.35f
        private const val MAX_PULL_MARGIN = 0.65f

        /** Signs that a key was meant are looked for this many points around the anchor */
        private const val EVIDENCE_REACH = 2
        private const val CLEAR_TURN = (PI / 4).toFloat()
    }
}
