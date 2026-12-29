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
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Compares a trace with one key sequence in detail: `-ln P(trace | keys)` up to a constant.
 *
 * The finger is assumed to start at the first key, to pass every other key in order and to stop at the last one,
 * on roughly straight lines. How far it misses a key is normally distributed, with three refinements:
 * errors along the direction of movement are larger than across where the finger turns back, all errors
 * of a trace share an unknown offset (people touch below or beside the center), and an unknown
 * scale (careful or sloppy, more likely sloppy if it is fast).
 */
internal class GlideMatcher(private val parameters: GlideParameters) {
    private lateinit var trace: GlideTrace
    private var profile: GlideProfile? = null
    private var invYScale = 1f
    private var invTwoBendSigmaSq = 1f / (2f * parameters.matchBendSigma * parameters.matchBendSigma)

    /** Points of the trace near each letter, in the order of the trace: [near] from letter * size to + [nearCount] */
    private val near = ShortArray(GlideModel.LETTERS * GlideTrace.MAX_POINTS)
    private val nearCount = IntArray(GlideModel.LETTERS)

    /** Maximum of [GlideTrace.slowdown] in the 3-point window around each point */
    private val maxSlowdown3 = FloatArray(GlideTrace.MAX_POINTS)

    /** Scratch buffers for packing valid entries of the previous DP row in [reach] */
    private val prevPoint = IntArray(GlideTrace.MAX_POINTS)
    private val prevCost = FloatArray(GlideTrace.MAX_POINTS)
    private val prevIdx = IntArray(GlideTrace.MAX_POINTS)

    /** Cached [bendCost], NaN if not known yet */
    private var bends = FloatArray(0)

    // Keys of the sequence without repetitions
    private val key = IntArray(MAX_KEYS)
    /** Usual distance of the finger from the center of the key */
    private val meanX = FloatArray(MAX_KEYS)
    private val meanY = FloatArray(MAX_KEYS)

    /** Inward Bezier corner-cutting (or hairpin overshoot) shift at each key */
    private val cShiftX = FloatArray(MAX_KEYS)
    private val cShiftY = FloatArray(MAX_KEYS)

    /** How often the key is repeated */
    private val stays = IntArray(MAX_KEYS)
    private val isEnd = BooleanArray(MAX_KEYS)
    private var hasThumbPull = false

    /** Distance and direction from the key before */
    private val distance = FloatArray(MAX_KEYS)
    private val directionX = FloatArray(MAX_KEYS)
    private val directionY = FloatArray(MAX_KEYS)

    // Inverse covariance matrix of the error at each key
    private val wxx = FloatArray(MAX_KEYS)
    private val wxy = FloatArray(MAX_KEYS)
    private val wyy = FloatArray(MAX_KEYS)

    /** 1 for a key in the middle of a straight line, 0 for a corner */
    private val pass = FloatArray(MAX_KEYS)

    /** Usual time at the key if it is not repeated, see [GlideTrace.dwell] */
    private val normalDwell = FloatArray(MAX_KEYS)

    // Lowest costs up to each point near a key (index: key * MAX_POINTS + number of the point), and the way there
    private val costs = FloatArray(MAX_KEYS * GlideTrace.MAX_POINTS)
    private val back = ShortArray(MAX_KEYS * GlideTrace.MAX_POINTS)

    /**
     * Where the finger arrived at a repeated key if it left it and came back: number of the point,
     * otherwise the same
     */
    private val arrival = ShortArray(MAX_KEYS * GlideTrace.MAX_POINTS)

    /** Number of points in the row of the first key: more than the start if the finger may leave it and come back */
    private var startCount = 1

    /** Where the finger arrived at the last key before it went on to the last point */
    private var endArrival = 0

    // How the last sequence fits, valid if it had a cost: its keys without repetitions and their points of the trace
    var keyCount = 0
        private set
    private val points = IntArray(MAX_KEYS)
    private val leavePoints = IntArray(MAX_KEYS)
    private val hasMoved = BooleanArray(MAX_KEYS)
    private val letterKey = IntArray(MAX_KEYS)

    /** Errors compared with those expected for an average person at this speed, squared */
    var meanSquareError = 0f
        private set

    fun key(k: Int) = key[k]

    fun point(k: Int) = points[k]

    /** Whether key [k] was hit more than once, and what the finger did there: come back, only rest, or neither */
    fun isRepeated(k: Int) = stays[k] > 0

    fun hasMoved(k: Int) = hasMoved[k]

    fun hasRested(k: Int) = !hasMoved[k] && trace.dwell[points[k]] - normalDwell[k] > HAS_RESTED_DWELL

    /** Unit vector from the key before [k], 0 if it's the same one */
    fun directionX(k: Int) = directionX[k]

    fun directionY(k: Int) = directionY[k]

    internal fun cornerShiftX(k: Int) = cShiftX[k]

    internal fun cornerShiftY(k: Int) = cShiftY[k]

    /** 1 if the finger just passed through, 0 if it turned */
    fun pass(k: Int) = pass[k]

    fun role(k: Int) = when (k) {
        0 -> GlideProfile.START
        keyCount - 1 -> GlideProfile.END
        else -> GlideProfile.MIDDLE
    }

    fun load(trace: GlideTrace, profile: GlideProfile?) {
        this.trace = trace
        this.profile = profile
        invTwoBendSigmaSq = 1f / (2f * parameters.matchBendSigma * parameters.matchBendSigma)
        val size = trace.size
        val yScale = if (trace.aspectY > 1.55f) 1f + (trace.aspectY - 1.55f) * 0.8f else 1f
        invYScale = 1f / yScale
        val slowdown = trace.slowdown
        if (size == 1) {
            maxSlowdown3[0] = slowdown[0]
        } else if (size >= 2) {
            maxSlowdown3[0] = max(slowdown[0], slowdown[1])
            for (i in 1 until size - 1) {
                maxSlowdown3[i] = max(slowdown[i], max(slowdown[i - 1], slowdown[i + 1]))
            }
            maxSlowdown3[size - 1] = max(slowdown[size - 1], slowdown[size - 2])
        }
        for (letter in 0 until GlideModel.LETTERS) {
            val kx = trace.keyX[letter] + (profile?.offsetX(GlideProfile.MIDDLE, letter) ?: 0f) +
                    trace.reach.shiftX[letter]
            val ky = trace.keyY[letter] + (profile?.offsetY(GlideProfile.MIDDLE, letter) ?: GlideParameters.TOUCH_OFFSET) +
                    trace.reach.shiftY[letter]
            val px = trace.reach.pullX[letter]
            val py = trace.reach.pullY[letter]
            val maxDist = if (px != 0f || py != 0f) {
                MAX_DISTANCE + min(MAX_PULL_DISTANCE_BONUS, PULL_DISTANCE_SCALE * sqrt(px * px + py * py))
            } else {
                MAX_DISTANCE
            }
            val maxDistSq = maxDist * maxDist
            var count = 0
            for (i in 0 until size) {
                val dx = trace.x[i] - kx
                val dy = (trace.y[i] - ky) * invYScale
                if (dx * dx + dy * dy < maxDistSq) near[letter * size + count++] = i.toShort()
            }
            nearCount[letter] = count
        }
        if (bends.size < size * size) bends = FloatArray(size * size)
        bends.fill(Float.NaN, 0, size * size)
    }

    private fun bendCost(from: Int, to: Int): Float {
        val span = to - from
        if (span < 2) return 0f
        val index = from * trace.size + to
        var cost = bends[index]
        if (cost.isNaN()) {
            cost = trace.bend(from, to) * invTwoBendSigmaSq +
                    if (span > 9) parameters.matchStopCost * trace.stopsBetween(from, to) else 0f
            bends[index] = cost
        }
        return cost
    }

    /** @return cost in nats, or [Float.MAX_VALUE] if the trace does not come near all keys */
    fun cost(letters: ByteArray, count: Int): Float {
        // costs that don't depend on how sloppy the trace is
        var fixed = 0f
        var keys = 0
        for (i in 0 until count) {
            val letter = letters[i].toInt()
            if (keys > 0 && key[keys - 1] == letter) {
                fixed += parameters.matchStayCost
                stays[keys - 1]++
            } else {
                stays[keys] = 0
                key[keys++] = letter
            }
        }
        // a single key is both start and end
        if (keys == 1) {
            stays[keys] = 0
            key[keys++] = key[0]
        }
        fixed += (keys - 2) * parameters.matchKeyOffset
        fixed += prepare(keys)

        costs[0] = distanceCost(0, 0) + signCost(0, 0)
        startCount = 1
        val first = key[0] * trace.size
        if (canReturn(0, keys) && nearCount[key[0]] > 0 && near[first].toInt() == 0) {
            startCount = nearCount[key[0]]
            costs.fill(Float.MAX_VALUE, 1, startCount)
            comeBack(0, startCount)
        }
        for (k in 1 until keys) {
            if (!reach(k, k == keys - 1, canReturn(k, keys))) return Float.MAX_VALUE
        }
        return fixed + finish(keys, costs[(keys - 1) * GlideTrace.MAX_POINTS])
    }

    /**
     * Whether the finger may leave key [k] and come back. If it's the only key, that's between its start
     * and its end
     */
    private fun canReturn(k: Int, keys: Int) = stays[k] > 0 && !isOnlyKey(keys)

    private fun isOnlyKey(keys: Int) = keys == 2 && key[0] == key[1]

    /** Cost of the way of a trace that belongs to one key: straight, or anything around it */
    private fun onlyKeyCost(): Float {
        val cost = bendCost(0, trace.size - 1)
        return if (nearCount[key[0]] == trace.size) min(cost, onlyKeyMoveCost()) else cost
    }

    private fun onlyKeyMoveCost(): Float {
        // circleOdds is already counted in signCost(0, 0) via repeatEvidence when stays[0] > 0
        return parameters.onlyKeyMoveCost - ln(profile?.moveRate ?: GlideProfile.MOVE_RATE)
    }

    /**
     * Cost of going away from repeated key [k] at one point and coming back to it at another. It replaces [signCost]:
     * the way takes its time, that's no rest
     */
    private fun excursionCost(k: Int, from: Int, to: Int): Float {
        if (from == to) return 0f
        if (trace.nearUntil[from] < to) return Float.MAX_VALUE
        val dx = trace.x[to] - trace.x[from]
        val dy = trace.y[to] - trace.y[from]
        return (dx * dx + dy * dy) / (2 * parameters.returnSigma * parameters.returnSigma) - signCost(k, from) +
                moveCost(k, from, to)
    }

    private fun moveCost(k: Int, from: Int, to: Int): Float {
        val circle = trace.circleAt(from, to)
        val dwell = max(trace.dwell[from], trace.dwell[to]) - normalDwell[k]
        val turned = trace.turned(from, to)
        return parameters.moveCost(trace, circle, turned, dwell, profile) - roundEvidence(k, turned)
    }

    private fun roundEvidence(k: Int, turned: Float) = if (stays[k] > 1) parameters.roundEvidence(turned) else 0f

    /** Lowers the costs of the points of key [k] that are reached by an excursion from another point of the same key */
    private fun comeBack(k: Int, count: Int) {
        val start = key[k] * trace.size
        val row = k * GlideTrace.MAX_POINTS
        // from the last to the first, so that nobody comes back twice
        for (j in count - 1 downTo 0) {
            arrival[row + j] = j.toShort()
            val to = near[start + j].toInt()
            for (i in j - 1 downTo 0) {
                val from = near[start + i].toInt()
                if (costs[row + i] == Float.MAX_VALUE) continue
                val excursion = excursionCost(k, from, to)
                if (excursion == Float.MAX_VALUE) continue
                val cost = costs[row + i] + excursion
                if (cost < costs[row + j]) {
                    costs[row + j] = cost
                    arrival[row + j] = i.toShort()
                }
            }
        }
    }

    /** Fills the row of key [k] from that of the key before, returns false if there is no way */
    private fun reach(k: Int, isLast: Boolean, canReturn: Boolean): Boolean {
        val size = trace.size
        // the same rest or circle is no sign for two keys
        val isRepeated = stays[k] > 0 && stays[k - 1] > 0
        val start = key[k] * size
        val startBefore = key[k - 1] * size
        val row = k * GlideTrace.MAX_POINTS
        val rowBefore = row - GlideTrace.MAX_POINTS
        val endsHere = isLast && !canReturn
        val count = if (endsHere) 1 else nearCount[key[k]]
        val countBefore = if (k == 1) startCount else nearCount[key[k - 1]]
        val isSameKey = key[k] == key[k - 1]
        var validBefore = 0
        for (i in 0 until countBefore) {
            val c = costs[rowBefore + i]
            if (c < Float.MAX_VALUE) {
                prevPoint[validBefore] = if (k == 1 && i == 0) 0 else near[startBefore + i].toInt()
                prevCost[validBefore] = c
                prevIdx[validBefore] = i
                validBefore++
            }
        }
        if (validBefore == 0) return false
        val firstValidFrom = prevPoint[0]
        var reachable = false
        if (!isSameKey && !isRepeated) {
            for (j in 0 until count) {
                val point = if (endsHere) size - 1 else near[start + j].toInt()
                if (point < firstValidFrom) {
                    costs[row + j] = Float.MAX_VALUE
                    continue
                }
                var best = Float.MAX_VALUE
                var bestIndex = 0
                for (p in 0 until validBefore) {
                    val from = prevPoint[p]
                    if (from > point) break
                    val base = prevCost[p]
                    if (base >= best) continue
                    val cost = base + bendCost(from, point)
                    if (cost < best) {
                        best = cost
                        bestIndex = prevIdx[p]
                    }
                }
                if (best < Float.MAX_VALUE) {
                    reachable = true
                    best += distanceCost(k, point) + signCost(k, point)
                }
                costs[row + j] = best
                back[row + j] = bestIndex.toShort()
            }
        } else {
            val onlyCost = if (isSameKey) onlyKeyCost() else 0f
            for (j in 0 until count) {
                val point = if (endsHere) size - 1 else near[start + j].toInt()
                if (point < firstValidFrom) {
                    costs[row + j] = Float.MAX_VALUE
                    continue
                }
                var best = Float.MAX_VALUE
                var bestIndex = 0
                for (p in 0 until validBefore) {
                    val from = prevPoint[p]
                    if (from > point) break
                    val base = prevCost[p]
                    if (base >= best) continue
                    var cost = base + if (isSameKey) onlyCost else bendCost(from, point)
                    if (isRepeated) cost += sharedEvidence(k, from, point)
                    if (cost < best) {
                        best = cost
                        bestIndex = prevIdx[p]
                    }
                }
                if (best < Float.MAX_VALUE) {
                    reachable = true
                    best += distanceCost(k, point) + signCost(k, point)
                }
                costs[row + j] = best
                back[row + j] = bestIndex.toShort()
            }
        }
        if (canReturn && reachable) {
            if (isLast) return comeToEnd(k, count)
            comeBack(k, count)
        } else {
            for (j in 0 until count) arrival[row + j] = j.toShort()
        }
        return reachable
    }

    /**
     * Like [comeBack], but the way always ends at the last point of the trace. It's the only one in the
     * row after this
     */
    private fun comeToEnd(k: Int, count: Int): Boolean {
        val start = key[k] * trace.size
        val row = k * GlideTrace.MAX_POINTS
        var best = Float.MAX_VALUE
        var bestIndex = 0
        for (i in count - 1 downTo 0) {
            val from = near[start + i].toInt()
            if (costs[row + i] == Float.MAX_VALUE) continue
            val excursion = excursionCost(k, from, trace.size - 1)
            if (excursion < Float.MAX_VALUE && costs[row + i] + excursion < best) {
                best = costs[row + i] + excursion
                bestIndex = i
            }
        }
        if (best == Float.MAX_VALUE) return false
        costs[row] = best
        back[row] = back[row + bestIndex]
        endArrival = near[start + bestIndex].toInt()
        return true
    }

    /** Sets up the error distribution of each key, returns the part of the cost that depends on the keys only */
    private fun prepare(keys: Int): Float {
        for (k in 1 until keys) {
            val dx = trace.keyX[key[k]] - trace.keyX[key[k - 1]]
            val dy = trace.keyY[key[k]] - trace.keyY[key[k - 1]]
            val length = sqrt(dx * dx + dy * dy)
            distance[k] = length
            directionX[k] = if (length > 0) dx / length else 0f
            directionY[k] = if (length > 0) dy / length else 0f
        }
        var cost = 0f
        keyCount = keys
        hasThumbPull = false
        for (k in 0 until keys) {
            val lk = key[k]
            if (trace.reach.pullX[lk] != 0f || trace.reach.pullY[lk] != 0f) hasThumbPull = true
            meanX[k] = (profile?.offsetX(role(k), lk) ?: 0f) + trace.reach.shiftX[lk]
            meanY[k] = (profile?.offsetY(role(k), lk) ?: GlideParameters.TOUCH_OFFSET) + trace.reach.shiftY[lk]
            cShiftX[k] = 0f
            cShiftY[k] = 0f
            var sigma = parameters.matchViaSigma
            normalDwell[k] = parameters.normalDwell
            // unit vector of the longer axis, and how much longer it is
            var ux = 0f
            var uy = 0f
            var stretch = 0f
            pass[k] = 0f
            isEnd[k] = k == 0 || k == keys - 1
            if (k == 0) {
                sigma = parameters.matchStartSigma
                val along = profile?.startAlong ?: 0f
                meanX[k] += along * directionX[1]
                meanY[k] += along * directionY[1]
                ux = directionX[1]
                uy = directionY[1]
                stretch = parameters.matchStartStretch
                normalDwell[k] += parameters.normalDwellStart
            } else if (k == keys - 1) {
                sigma = parameters.matchEndSigma
                ux = directionX[k]
                uy = directionY[k]
                stretch = parameters.matchEndStretch
                val along = profile?.endAlong ?: 0f
                meanX[k] += along * ux
                meanY[k] += along * uy
                normalDwell[k] += parameters.normalDwellEnd
            } else {
                ux = directionX[k + 1] - directionX[k]
                uy = directionY[k + 1] - directionY[k]
                val norm = sqrt(ux * ux + uy * uy)
                val turn = norm / 2 // sin of half the angle
                if (norm > 0) {
                    ux /= norm
                    uy /= norm
                }
                val turnSq = turn * turn
                stretch = parameters.matchTurnStretch * turnSq
                pass[k] = max(0f, 1 - turn / PASS_TURN)
                normalDwell[k] += parameters.normalDwellStraight * (1 - turnSq)
                if (stays[k] == 0) {
                    val minSeg = min(min(distance[k], distance[k + 1]), 2f)
                    val speedBoost = 1f + 0.25f * max(0f, trace.lnSpeed)
                    val cut = parameters.cornerCut * minSeg * turn * max(0f, 1f - 0.85f * turnSq) * speedBoost -
                            parameters.turnOvershoot * turnSq * turnSq
                    cShiftX[k] = cut * ux
                    cShiftY[k] = cut * uy
                    meanX[k] += cShiftX[k]
                    meanY[k] += cShiftY[k]
                }
            }
            val growth = 1 + parameters.distanceGrowth * (ln(1 + distance[max(k, 1)]) - AVERAGE_LN_DISTANCE)
            sigma *= growth
            // (sigma^2 (1 + stretch u u^T))^-1
            val w = 1 / (sigma * sigma)
            val reduce = w * stretch / (1 + stretch)
            wxx[k] = w - reduce * ux * ux
            wxy[k] = -reduce * ux * uy
            wyy[k] = w - reduce * uy * uy
            cost += ln(1 + stretch) / 2 + 2 * ln(growth)
        }
        return cost
    }

    private fun distanceCost(k: Int, point: Int): Float {
        val ex = trace.x[point] - trace.keyX[key[k]] - meanX[k]
        val ey = (trace.y[point] - trace.keyY[key[k]] - meanY[k]) * invYScale
        return (wxx[k] * ex * ex + 2 * wxy[k] * ex * ey + wyy[k] * ey * ey) / 2
    }

    /** What was counted at repeated key [k] - 1 and is counted again at [k] */
    private fun sharedEvidence(k: Int, from: Int, point: Int): Float {
        val circle = trace.circleAt(from, point)
        val isSameRest = (point - from) * trace.step <= GlideTrace.DWELL_SIZE
        if (circle < 0 && !isSameRest) return 0f
        return max(parameters.repeatEvidence(trace, from, normalDwell[k - 1], profile), 0f)
    }

    /** People slow down at keys they aim at, and even more so where they type a letter twice */
    private fun signCost(k: Int, point: Int): Float {
        if (stays[k] == 0) return passCost(k, point)
        val extraDwell = if (stays[k] >= 2) parameters.secondDwellEvidence(trace, point, normalDwell[k]) else 0f
        return passCost(k, point) - roundEvidence(k, trace.turnedAround(point)) - extraDwell -
                parameters.repeatEvidence(trace, point, normalDwell[k], profile)
    }

    private fun passCost(k: Int, point: Int): Float {
        if (isEnd[k]) return 0f
        val missing = 1 - maxSlowdown3[point]
        return missing *
                (parameters.matchTurnCost + (parameters.matchPassCost - parameters.matchTurnCost) * pass[k])
    }

    /**
     * People can show that auxiliary letters follow by resting on the key before them. Only valid after [cost] of the
     * same [letters].
     * @param beforeAux bit mask of letters, see [GlideSearch.lettersBeforeAux]
     * @param auxMask bit mask of auxiliary letters, see [GlideSearch.auxMask]
     */
    fun restCost(letters: ByteArray, count: Int, beforeAux: Int, auxMask: Int = 0): Float {
        if ((beforeAux == 0 && auxMask == 0) || count <= 0) return 0f
        var keyIdx = -1
        var lastNonAuxIdx = -1
        for (i in 0 until count) {
            if (keyIdx < 0 || key[keyIdx] != letters[i].toInt()) keyIdx++
            letterKey[i] = keyIdx
            if ((auxMask ushr i and 1) == 0) lastNonAuxIdx = i
        }
        var cost = 0f
        var spanHasPreAuxRest = false
        var lastBeforeAuxKey = -1
        for (i in 0 until count) {
            if ((beforeAux ushr i and 1) != 0) {
                spanHasPreAuxRest = false
                val k = letterKey[i]
                lastBeforeAuxKey = k
                val echoesAux = i < count - 1 && letters[i + 1] == letters[i]
                val is1LetterAux = i + 2 >= count || (auxMask ushr (i + 2) and 1) == 0
                val rawRest = max(trace.restNear(points[k]), trace.restNear(leavePoints[k]))
                if (echoesAux && !is1LetterAux && stays[k] == 1 && hasMoved[k] &&
                    (trace.circleAt(points[k]) >= 0 || rawRest <= parameters.auxRestTime)
                ) {
                    cost += parameters.auxMoveCost
                }
                val isEndKey = k == 0 || k == keyCount - 1
                if (echoesAux && is1LetterAux && k == keyCount - 1 && stays[k] == 1 && !isOnlyKey(keyCount)) {
                    val restBonus = if (rawRest > parameters.auxEchoEndRestTime) {
                        val rest = ln(rawRest / parameters.auxEchoEndRestTime) /
                                ln(parameters.auxEchoEndLongRestTime / parameters.auxEchoEndRestTime)
                        parameters.auxEchoEndRestWeight * rest.coerceIn(0f, 1f)
                    } else 0f
                    val moveBonus = if (hasMoved[k] && trace.turned(points[k], trace.size - 1) >= GlideParameters.CLEAR_RETURN) {
                        parameters.auxEchoEndMoveBonus
                    } else 0f
                    val echoBonus = max(restBonus, moveBonus)
                    cost -= echoBonus
                    if (echoBonus > 0f) spanHasPreAuxRest = true
                    continue
                }
                // the finger also rests at both ends, for other reasons, unless the key was repeated there
                if (isEndKey && stays[k] == 0) continue
                // Block unexplained repeat circles (stays == 0) from triggering bogus pre-aux rest (e.g. buui -> buI),
                // while preserving legitimate repeated-key circles followed by pause (e.g. wwLD).
                if (!echoesAux && stays[k] == 0 &&
                    trace.circleAt(points[k]).let { it >= 0 && parameters.circleOdds(trace, it) > 0f }
                ) {
                    continue
                }
                // A normal ~120-140ms repeat dwell on a repeated key (e.g. uu in uuru, iii in niiilema) already
                // accumulates restNear; require a clearly longer deliberate aux pause unless the finger moved.
                val useRepeatedEndThreshold = isEndKey && stays[k] > 0 && !hasMoved[k]
                val preAuxStays = stays[k] - if (echoesAux) 1 else 0
                val interiorRepeatShift = if (!isEndKey && preAuxStays > 0 && !hasMoved[k]) {
                    INTERIOR_REPEAT_REST_SHIFT_MS * preAuxStays
                } else 0f
                val restStart =
                    (if (useRepeatedEndThreshold) parameters.auxRepeatedEndRestTime else parameters.auxRestTime) +
                            interiorRepeatShift
                if (rawRest <= restStart) continue
                val restEnd =
                    (if (useRepeatedEndThreshold) parameters.auxRepeatedEndLongRestTime else parameters.auxLongRestTime) +
                            interiorRepeatShift
                val rest = (ln(rawRest / restStart) / ln(restEnd / restStart)).coerceIn(0f, 1f)
                var bonus = parameters.auxRestWeight * rest
                // Whenever stays[k] > 0 (either echoing the first aux letter like hcCK/uijmMO, or an already-repeated
                // base key like niii in niiiKlema), its dwell was already rewarded in signCost(); avoid double-counting.
                if (stays[k] > 0) {
                    var repeatBonus = max(parameters.repeatEvidence(trace, points[k], normalDwell[k], profile), 0f)
                    if (stays[k] >= 2) {
                        repeatBonus += parameters.secondDwellEvidence(trace, points[k], normalDwell[k])
                    }
                    bonus = max(bonus - repeatBonus, 0f)
                }
                cost -= bonus
                if (bonus > 0f || stays[k] == 0) spanHasPreAuxRest = true
            } else if ((auxMask ushr i and 1) != 0) {
                if (i < lastNonAuxIdx) {
                    val k = letterKey[i]
                    if (!spanHasPreAuxRest) {
                        // Firewall guard 1: strongly collinear interior pass-through aux without pre-aux pause
                        if (k in 1 until keyCount - 1 && stays[k] == 0 && pass[k] > COLLINEAR_PASS_MIN) {
                            cost += parameters.auxCollinearPassCost * pass[k] * (1f - maxSlowdown3[points[k]])
                        }
                        // Firewall guard 2: echo-next in-word aux (e.g. xtXxi) without pre-aux pause, move, or dwell
                        if (i + 1 < count && (auxMask ushr (i + 1) and 1) == 0 && letters[i] == letters[i + 1] &&
                            !hasMoved[k] && trace.restNear(points[k]) < parameters.auxEchoEndRestTime
                        ) {
                            val dwellExcess = trace.dwell[points[k]] - normalDwell[k]
                            if (dwellExcess < CLEAR_REST) {
                                cost += parameters.auxEchoNextNoRepeatCost *
                                        ((CLEAR_REST - dwellExcess) / CLEAR_REST).coerceIn(0f, 1f)
                            }
                        }
                    } else if (i + 1 < count && (auxMask ushr (i + 1) and 1) == 0 && letters[i] == letters[i + 1] &&
                        !hasMoved[k] && trace.restNear(points[k]) < ECHO_NEXT_PAUSED_REST_MAX
                    ) {
                        // Even with a pre-aux pause, if the finger did not dwell at all on an echo-next key
                        // (e.g. paused xrZE hijacked by xrZze), penalize the phantom repetition.
                        val dwellExcess = trace.dwell[points[k]] - normalDwell[k]
                        if (dwellExcess < 0f) {
                            cost += ECHO_NEXT_PAUSED_NO_REPEAT_COST
                        }
                    }
                }
            } else {
                spanHasPreAuxRest = false
            }
        }
        // Double-letter 2-aux at end (e.g. dcZZ, hcKK), only when spatially separated from the pre-aux key
        if (count >= 2 &&
            (auxMask ushr (count - 2) and 1) != 0 &&
            (auxMask ushr (count - 1) and 1) != 0 &&
            letters[count - 2] == letters[count - 1]
        ) {
            val kEnd = letterKey[count - 1]
            if (kEnd == keyCount - 1 && stays[kEnd] == 1 && !isOnlyKey(keyCount) &&
                lastBeforeAuxKey >= 0 && distance[kEnd] > DOUBLE_AUX_MIN_DISTANCE &&
                points[kEnd] - points[lastBeforeAuxKey] > DOUBLE_AUX_MIN_POINT_GAP
            ) {
                val endRest = max(trace.restNear(points[kEnd]), trace.restNear(leavePoints[kEnd]))
                val restBonus = if (endRest > parameters.auxEchoEndRestTime) {
                    val rest = (ln(endRest / parameters.auxEchoEndRestTime) /
                            ln(parameters.auxEchoEndLongRestTime / parameters.auxEchoEndRestTime)).coerceIn(0f, 1f)
                    parameters.doubleAuxEndRestWeight * rest
                } else 0f
                val moveBonus = if (hasMoved[kEnd] &&
                    trace.turned(points[kEnd], trace.size - 1) >= GlideParameters.CLEAR_RETURN
                ) {
                    parameters.doubleAuxEndMoveBonus
                } else 0f
                cost -= max(restBonus, moveBonus)
            }
        }
        return cost
    }

    /**
     * What the costs don't tell apart, for [GlideNeuralReranker]. Only valid after [cost] and [restCost] of the same
     * [letters]: writes [SIGNS] numbers to [out] from [offset] on
     */
    fun signs(letters: ByteArray, count: Int, beforeAux: Int, auxMask: Int, out: FloatArray, offset: Int) {
        out.fill(0f, offset, offset + SIGNS)
        if (count <= 0) return
        var keyIdx = -1
        var beforeAuxKeys = 0
        var auxKeys = 0
        for (i in 0 until count) {
            if (keyIdx < 0 || key[keyIdx] != letters[i].toInt()) keyIdx++
            if ((beforeAux ushr i and 1) != 0) beforeAuxKeys = beforeAuxKeys or (1 shl keyIdx)
            if ((auxMask ushr i and 1) != 0) auxKeys = auxKeys or (1 shl keyIdx)
        }
        var worst = 0f
        var second = 0f
        var worstAux = 0f
        var auxRest = 0f
        var auxDwell = -2f
        var otherRest = 0f
        var missedTurn = 0f
        var missedAux = 0f
        var weakRepeat = 0f
        for (k in 0 until keyCount) {
            val point = points[k]
            val error = min(distanceCost(k, point), 12f)
            if (error > worst) {
                second = worst
                worst = error
            } else if (error > second) second = error
            val slow = maxSlowdown3[point]
            val rest = max(trace.restNear(point), trace.restNear(leavePoints[k]))
            if ((auxKeys ushr k and 1) != 0) {
                worstAux = max(worstAux, error)
                if (!isEnd[k]) missedAux = max(missedAux, 1 - slow)
            }
            if (!isEnd[k]) missedTurn = max(missedTurn, (1 - slow) * (1 - pass[k]))
            if ((beforeAuxKeys ushr k and 1) != 0) {
                auxRest = max(auxRest, rest)
                auxDwell = max(auxDwell, trace.dwell[point] - normalDwell[k])
            } else if (!isEnd[k] && stays[k] == 0) {
                otherRest = max(otherRest, rest)
            }
            if (stays[k] > 0 && !hasMoved[k]) {
                weakRepeat = max(weakRepeat, 1.5f - (trace.dwell[point] - normalDwell[k]))
            }
        }
        out[offset] = worst
        out[offset + 1] = second
        out[offset + 2] = min(distanceCost(keyCount - 1, points[keyCount - 1]), 12f)
        out[offset + 3] = worstAux
        out[offset + 4] = min(meanSquareError, 6f)
        out[offset + 5] = ln(1 + auxRest / 100)
        out[offset + 6] = if (beforeAuxKeys == 0) 0f else auxDwell.coerceIn(-2f, 3f)
        out[offset + 7] = ln(1 + otherRest / 100)
        out[offset + 8] = missedTurn
        out[offset + 9] = missedAux
        out[offset + 10] = weakRepeat.coerceIn(0f, 4f)
    }

    /**
     * Describes what the finger did at every key of the letters that were given to [cost] just before: [KEY_SIGNS] numbers
     * for each of them. Costs only say how unlikely a trace is, this says why.
     * @param beforeAux bits of the letters before auxiliary ones
     * @param auxMask bits of the auxiliary letters
     * @return number of keys, at most [MAX_SIGN_KEYS]
     */
    fun keySigns(letters: ByteArray, count: Int, beforeAux: Int, auxMask: Int, out: FloatArray, offset: Int): Int {
        val keys = min(keyCount, MAX_SIGN_KEYS)
        var beforeAuxKeys = 0
        var auxKeys = 0
        var i = 0
        for (k in 0 until keyCount) {
            // the only key is both start and end
            if (i >= count) break
            while (i < count && letters[i].toInt() == key[k]) {
                if ((beforeAux ushr i and 1) != 0) beforeAuxKeys = beforeAuxKeys or (1 shl k)
                if ((auxMask ushr i and 1) != 0) auxKeys = auxKeys or (1 shl k)
                i++
            }
        }
        for (k in 0 until keys) {
            val point = points[k]
            val o = offset + k * KEY_SIGNS
            val dx = trace.x[point] - trace.keyX[key[k]] - meanX[k] - cShiftX[k]
            val dy = trace.y[point] - trace.keyY[key[k]] - meanY[k] - cShiftY[k]
            val next = if (k + 1 < keyCount) k + 1 else k
            val inX = if (k == 0) 0f else directionX[k]
            val inY = if (k == 0) 0f else directionY[k]
            val outX = if (next == k) 0f else directionX[next]
            val outY = if (next == k) 0f else directionY[next]
            out[o] = dx
            out[o + 1] = dy
            // along and across the way to this key and from it
            out[o + 2] = dx * inX + dy * inY
            out[o + 3] = dx * inY - dy * inX
            out[o + 4] = dx * outX + dy * outY
            out[o + 5] = dx * outY - dy * outX
            out[o + 6] = min(distanceCost(k, point), 12f) / 4
            out[o + 7] = maxSlowdown3[point]
            out[o + 8] = (trace.dwell[point] - normalDwell[k]).coerceIn(-3f, 3f)
            out[o + 9] = ln(1 + max(trace.restNear(point), trace.restNear(leavePoints[k])) / 100)
            out[o + 10] = trace.turn[point]
            out[o + 11] = inX * outX + inY * outY
            out[o + 12] = if (k == 0) 0f else min(distance[k], 9f) / 3
            out[o + 13] = if (next == k) 0f else min(distance[next], 9f) / 3
            out[o + 14] = if (k == 0) 0f else min(bendCost(leavePoints[k - 1], point), 12f) / 4
            out[o + 15] = if (k == 0) 1f else 0f
            out[o + 16] = if (k == keyCount - 1) 1f else 0f
            out[o + 17] = min(stays[k], 2).toFloat()
            out[o + 18] = if (hasMoved[k]) 1f else 0f
            out[o + 19] = if ((auxKeys ushr k and 1) != 0) 1f else 0f
            out[o + 20] = if ((beforeAuxKeys ushr k and 1) != 0) 1f else 0f
            out[o + 21] = (trace.keyX[key[k]] - trace.keyX[LETTER_Q]) / 5 - 1
            for (j in o until o + KEY_SIGNS) out[j] = if (out[j].isFinite()) out[j].coerceIn(-SIGN_LIMIT, SIGN_LIMIT) else 0f
        }
        return keys
    }

    /** Takes the offset, thumb reach residual, and error scale into account that all keys have in common */
    private fun finish(keys: Int, total: Float): Float {
        val size = trace.size
        val offsetPrecision = 1 / (parameters.offsetSigma * parameters.offsetSigma)
        val pullPrecision = if (hasThumbPull) 1f / (parameters.pullPriorSigma * parameters.pullPriorSigma) else 1f
        var sumX = 0f
        var sumY = 0f
        var sumP = 0f
        var axx = offsetPrecision
        var axy = 0f
        var ayy = offsetPrecision
        var axp = 0f
        var ayp = 0f
        var app = pullPrecision
        var index = 0
        var signs = 0f
        for (k in keys - 1 downTo 0) {
            val lk = key[k]
            val start = lk * size
            val row = k * GlideTrace.MAX_POINTS
            val point: Int
            var leave = size - 1
            if (k == keys - 1) {
                point = if (canReturn(k, keys)) endArrival else size - 1
                if (isOnlyKey(keys) && onlyKeyCost() < bendCost(0, size - 1)) signs += onlyKeyCost()
            } else if (k == 0) {
                point = 0
                leave = if (index > 0) near[start + index].toInt() else 0
            } else {
                leave = near[start + index].toInt()
                index = arrival[row + index].toInt()
                point = near[start + index].toInt()
            }
            signs += excursionCost(k, point, leave)
            points[k] = point
            leavePoints[k] = leave
            val circle = trace.circleAt(point)
            hasMoved[k] = leave != point || circle >= 0 && parameters.circleOdds(trace, circle) > CLEAR_CIRCLE
            val ex = trace.x[point] - trace.keyX[lk] - meanX[k]
            val ey = (trace.y[point] - trace.keyY[lk] - meanY[k]) * invYScale
            val fx = wxx[k] * ex + wxy[k] * ey
            val fy = wxy[k] * ex + wyy[k] * ey
            sumX += fx
            sumY += fy
            axx += wxx[k]
            axy += wxy[k]
            ayy += wyy[k]
            if (hasThumbPull) {
                val px = trace.reach.pullX[lk]
                val py = trace.reach.pullY[lk] * invYScale
                sumP += px * fx + py * fy
                val wxp = wxx[k] * px + wxy[k] * py
                val wyp = wxy[k] * px + wyy[k] * py
                axp += wxp
                ayp += wyp
                app += px * wxp + py * wyp
            }
            signs += signCost(k, point)
            if (k < keys - 1 && stays[k] > 0 && stays[k + 1] > 0) signs += sharedEvidence(k + 1, leave, points[k + 1])
            index = if (k > 0) back[row + index].toInt() else 0
        }
        val determinant = axx * ayy - axy * axy
        var explained = (ayy * sumX * sumX - 2 * axy * sumX * sumY + axx * sumY * sumY) / determinant / 2
        var logDetHalf = ln(determinant / (offsetPrecision * offsetPrecision)) / 2
        if (hasThumbPull) {
            val invDet2 = 1f / determinant
            val vX = (ayy * axp - axy * ayp) * invDet2
            val vY = (-axy * axp + axx * ayp) * invDet2
            val oX0 = (ayy * sumX - axy * sumY) * invDet2
            val oY0 = (-axy * sumX + axx * sumY) * invDet2
            val schurP = max(app - (axp * vX + ayp * vY), pullPrecision)
            val resP = sumP - (axp * oX0 + ayp * oY0)
            explained += 0.5f * (resP * resP) / schurP
            logDetHalf += 0.5f * ln(schurP / pullPrecision)
        }
        val squares = max(total - signs - explained, 0f)
        val freedom = 2 * keys + parameters.bendFreedom * (keys - 1)
        val speedScale = parameters.speedExponent * trace.lnSpeed
        meanSquareError = 2 * squares / freedom * exp(-2 * speedScale)
        // average over careful and sloppy traces
        var likelihood = 0.0
        val careful = ln(parameters.carefulScale)
        val sloppy = ln(parameters.sloppyScale)
        val userScale = (profile?.lnScale ?: 0f) + speedScale
        val reference = squares * exp(-2 * (userScale + sloppy))
        for (i in 0 until SCALES) {
            val lnScale = userScale + careful + (sloppy - careful) * i / (SCALES - 1)
            val part = squares * exp(-2 * lnScale)
            likelihood += exp((-part + reference - freedom * lnScale).toDouble())
        }
        return signs + logDetHalf + reference -
                ln(likelihood / SCALES).toFloat()
    }

    companion object {
        private const val MAX_KEYS = GlideSearch.MAX_LETTERS + 2

        /** Length of what [signs] writes */
        const val SIGNS = 11

        /** Numbers for each key, see [keySigns] */
        const val KEY_SIGNS = 22
        const val MAX_SIGN_KEYS = 16
        private const val SIGN_LIMIT = 4f
        private const val LETTER_Q = 'q' - 'a'

        /** in key widths */
        private const val MAX_DISTANCE = 1.5f
        private const val PULL_DISTANCE_SCALE = 0.35f
        private const val MAX_PULL_DISTANCE_BONUS = 0.55f

        /** See [GlideParameters.circleOdds]: that's hardly by chance */
        private const val CLEAR_CIRCLE = 2.5f

        /** Longer than usual by this much (ln) is a clear rest for firewall guards, or an observable repeat dwell */
        private const val CLEAR_REST = 0.75f
        private const val HAS_RESTED_DWELL = 0.38f

        /** Extra pre-aux rest threshold shift (ms) per pre-aux stay on a repeated interior key (e.g. niii in niiilema) */
        private const val INTERIOR_REPEAT_REST_SHIFT_MS = 140f

        /** Mean of ln(1 + distance from key to key) */
        private const val AVERAGE_LN_DISTANCE = 1.2f

        /** Sine of half the angle from which on a key is a corner and not on the way */
        private val PASS_TURN = sin(PI / 8).toFloat()

        private const val SCALES = 7

        /** Minimum pass-through linearity for interior collinear aux penalty (protects bent real aux like viFdc) */
        private const val COLLINEAR_PASS_MIN = 0.60f

        /** Guards against phantom echo-next in-word aux (e.g. xrZze) when pre-aux pause exists but no repeat dwell occurs */
        private const val ECHO_NEXT_PAUSED_REST_MAX = 70f
        private const val ECHO_NEXT_PAUSED_NO_REPEAT_COST = 1.20f

        /** Minimum separation from pre-aux key before awarding end-dwell credit to double-letter 2-aux (e.g. dcZZ, hcKK) */
        private const val DOUBLE_AUX_MIN_DISTANCE = 1.25f
        private const val DOUBLE_AUX_MIN_POINT_GAP = 6
    }
}
