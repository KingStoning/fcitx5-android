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
    private var dyScale = 1f
    private var startSigma = parameters.startSigma
    private var endSigma = parameters.endSigma
    private var viaSigma = parameters.viaSigma
    private var bendSigma = parameters.bendSigma

    // used slots in the order of the trace
    private val order = IntArray(COUNT)
    private var used = 0

    fun load(trace: GlideTrace, profile: GlideProfile?, thumb: GlideThumb? = null) {
        this.profile = profile
        dyScale = 1f + (trace.aspectY - 1f) * 0.5f
        val thumbScale = if (thumb != null) 1.12f else 1f
        startSigma = parameters.startSigma * thumbScale
        endSigma = parameters.endSigma * thumbScale
        viaSigma = parameters.viaSigma * thumbScale
        bendSigma = parameters.bendSigma * (if (thumb != null) 1.10f else 1f)
        letters = 0
        startLetters = 0
        used = 0
        point.fill(-1)
        slots.fill(0)
        auxRestBonus.fill(0f)
        for (letter in 0 until GlideModel.LETTERS) findAnchors(trace, letter)
        sortByPoint()
        val logRestRatio = ln(parameters.auxLongRestTime / parameters.auxRestTime)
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
            )
            val isMiddle = slotInKey != 0 && slotInKey != SLOTS - 1
            if (isMiddle || trace.restNear(p) >= parameters.auxRestTime) {
                val paceRest = trace.paceRestNear(p)
                if (paceRest > parameters.auxRestTime && logRestRatio > 0f) {
                    val restFrac = (ln(paceRest / parameters.auxRestTime) / logRestRatio).coerceIn(0f, 1f)
                    auxRestBonus[slot] = parameters.searchAuxRestWeight * restFrac
                }
            }
        }
        fillTransitions(trace)
        fillRemaining()
    }

    private fun squareDistance(trace: GlideTrace, letter: Int, role: Int, i: Int): Float {
        val dx = trace.x[i] - trace.keyX[letter] - (profile?.offsetX(role, letter) ?: 0f) - trace.reach.shiftX[letter]
        val dy = trace.y[i] - trace.keyY[letter] - (profile?.offsetY(role, letter) ?: 0f) - trace.reach.shiftY[letter]
        val sdy = dy / dyScale
        return dx * dx + sdy * sdy
    }

    /** Normal distribution, but now and then a key is missed by far */
    private fun distanceCost(square: Float, sigma: Float) =
        -ln(exp(-square / (2 * sigma * sigma)) + exp(-parameters.outlierCost))

    private fun findAnchors(trace: GlideTrace, letter: Int) {
        val last = trace.size - 1
        val start = squareDistance(trace, letter, GlideProfile.START, 0)
        if (start < MAX_END_DISTANCE * MAX_END_DISTANCE) {
            startLetters = startLetters or (1 shl letter)
            add(letter, 0, 0, distanceCost(start, startSigma))
        }
        val end = squareDistance(trace, letter, GlideProfile.END, last)
        if (end < MAX_END_DISTANCE * MAX_END_DISTANCE) {
            add(letter, SLOTS - 1, last, distanceCost(end, endSigma))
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
                slot = addBetween(trace, letter, slot, best, bestSquare)
                bestSquare = Float.MAX_VALUE
                highest = square
            } else if (bestSquare == Float.MAX_VALUE) {
                highest = max(highest, square)
            }
        }
        if (bestSquare < Float.MAX_VALUE) addBetween(trace, letter, slot, best, bestSquare)
    }

    private fun addBetween(trace: GlideTrace, letter: Int, slot: Int, i: Int, square: Float): Int {
        if (square >= MAX_DISTANCE * MAX_DISTANCE) return slot
        var turn = 0f
        var slowdown = 0f
        for (j in max(i - EVIDENCE_REACH, 0)..min(i + EVIDENCE_REACH, trace.size - 1)) {
            turn = max(turn, trace.turn[j])
            slowdown = max(slowdown, trace.slowdown[j])
        }
        val evidence = min(turn / CLEAR_TURN + slowdown, 1f)
        val cost = distanceCost(square, viaSigma) + parameters.passCost * (1 - evidence)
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
        for (i in 0 until used) {
            val from = order[i]
            for (j in 0 until used) {
                val to = order[j]
                transition[from * COUNT + to] = transitionCost(trace, from, to)
            }
        }
    }

    private fun transitionCost(trace: GlideTrace, from: Int, to: Int): Float {
        if (from == to) return parameters.stayCost
        val a = point[from]
        val b = point[to]
        if (a > b || to % SLOTS == 0 || from % SLOTS == SLOTS - 1) return UNREACHABLE
        val dx = trace.x[b] - trace.x[a]
        val dy = trace.y[b] - trace.y[a]
        val length = sqrt(dx * dx + dy * dy)
        // away from the key and back
        if (from / SLOTS == to / SLOTS && trace.nearUntil[a] >= b) {
            return parameters.stayCost + parameters.excursionCost + 1.5f
        }
        val sigma = bendSigma + parameters.bendSigmaPerWidth * length
        return trace.bend(a, b) / (2 * sigma * sigma) * (1 + parameters.searchBendWeight * (b - a) * trace.step) +
                parameters.stopCost * trace.stopsBetween(a, b)
    }

    private fun fillRemaining() {
        for (i in used - 1 downTo 0) {
            val from = order[i]
            var best = if (from % SLOTS == SLOTS - 1) 0f else UNREACHABLE
            for (j in used - 1 downTo 0) {
                val to = order[j]
                if (to == from || i >= j) continue
                val value = transition[from * COUNT + to] + cost[to] + remaining[to] + parameters.letterCost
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

        /** Signs that a key was meant are looked for this many points around the anchor */
        private const val EVIDENCE_REACH = 2
        private const val CLEAR_TURN = (PI / 4).toFloat()
    }
}
