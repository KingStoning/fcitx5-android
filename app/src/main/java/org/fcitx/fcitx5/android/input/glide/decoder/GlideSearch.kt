/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import java.util.Arrays
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Beam search, letter by letter, for words whose keys can be found along the trace in the right order
 */
internal class GlideSearch(private val model: GlideModel, private val parameters: GlideParameters) {

    /** Hypotheses with the same number of letters */
    private class Level(val capacity: Int) {
        var size = 0
        /** Position in the trie, for auxiliary letters the word before them */
        val node = IntArray(capacity)
        val letter = ByteArray(capacity)
        /** Letter before [letter], also when it was typed before the trace, or -1 */
        val letterBefore = ByteArray(capacity)
        /** Letters since the start of the word */
        val position = ByteArray(capacity)
        /** Number of auxiliary letters at the end */
        val auxLetters = ByteArray(capacity)
        val auxEntry = IntArray(capacity)
        /** Last syllable before the current word, or -1 */
        val syllableBefore = ShortArray(capacity)
        /** The word before the current one, see [GlideModel.context], or -1 */
        val context = IntArray(capacity)
        /** The current word is not the first one of the trace */
        val isNextWord = BooleanArray(capacity)
        /** Whether any multi-syllable word in this hypothesis has auxiliary letters attached */
        val hasWordAux = BooleanArray(capacity)
        /** Language cost without the unfinished word */
        val language = FloatArray(capacity)
        /** Added to it when the unfinished word is not listed among those that follow [context] */
        val unlisted = FloatArray(capacity)
        /** Index in the trail of the hypothesis this one extends */
        val parent = IntArray(capacity)
        /** Node and auxiliary code of the word that was finished before [letter], or -1 */
        val finishedNode = IntArray(capacity)
        val finishedAux = IntArray(capacity)
        /** Cost of the trace so far, for each anchor of [letter] */
        val trace = FloatArray(capacity * GlideAnchors.SLOTS)
        /** Estimated cost of the whole trace */
        val priority = FloatArray(capacity)

        fun move(from: Int, to: Int) {
            node[to] = node[from]
            letter[to] = letter[from]
            letterBefore[to] = letterBefore[from]
            position[to] = position[from]
            auxLetters[to] = auxLetters[from]
            auxEntry[to] = auxEntry[from]
            syllableBefore[to] = syllableBefore[from]
            context[to] = context[from]
            isNextWord[to] = isNextWord[from]
            hasWordAux[to] = hasWordAux[from]
            language[to] = language[from]
            unlisted[to] = unlisted[from]
            parent[to] = parent[from]
            finishedNode[to] = finishedNode[from]
            finishedAux[to] = finishedAux[from]
            System.arraycopy(trace, from * GlideAnchors.SLOTS, trace, to * GlideAnchors.SLOTS, GlideAnchors.SLOTS)
            priority[to] = priority[from]
        }
    }

    private val beamSize = parameters.beamSize
    private var current = Level(beamSize * 4)
    private var next = Level(beamSize * 4)
    private val sorted = FloatArray(beamSize * 4)
    /** Hypotheses with a higher priority value are not worth to be kept */
    private var limit = 0f

    // All hypotheses that were extended, to find the letters of a result
    private val trailCapacity = beamSize * (MAX_LETTERS + 1)
    private val trailParent = IntArray(trailCapacity)
    private val trailLetter = ByteArray(trailCapacity)
    private val trailNode = IntArray(trailCapacity)
    private val trailAux = IntArray(trailCapacity)
    private val trailAuxLetters = ByteArray(trailCapacity)
    private var trailSize = 0

    // Finished results, unordered, deduplicated by key sequence
    var resultCount = 0
        private set
    val resultCost = FloatArray(MAX_RESULTS)
    /** The part of the cost that does not come from the trace, without weight */
    val resultLanguage = FloatArray(MAX_RESULTS)
    /** True if any multi-syllable word in the result has auxiliary letters attached */
    val resultWordAux = BooleanArray(MAX_RESULTS)
    private val resultTrail = IntArray(MAX_RESULTS)
    private val resultNode = IntArray(MAX_RESULTS)
    private val resultAux = IntArray(MAX_RESULTS)
    private val resultAuxLetters = ByteArray(MAX_RESULTS)
    private val resultHash = LongArray(MAX_RESULTS)
    private val keyBuilder = StringBuilder(MAX_LETTERS)
    private var worstResult = 0

    private val scratch = FloatArray(GlideAnchors.SLOTS)
    private lateinit var anchors: GlideAnchors
    private var aux = GlideAux.Off
    private var auxCostOfUser = 0f

    fun run(anchors: GlideAnchors, context: GlideContext, profile: GlideProfile? = null) {
        this.anchors = anchors
        aux = context.aux
        auxCostOfUser = profile?.auxCost ?: 0f
        trailSize = 0
        resultCount = 0
        worstResult = 0
        next.size = 0
        limit = Float.MAX_VALUE
        start(context)
        for (length in 1..MAX_LETTERS) {
            shrink(next)
            if (next.size == 0) break
            val finished = current
            current = next
            next = finished
            next.size = 0
            limit = bestResult() + parameters.beamWidth
            for (i in 0 until current.size) extend(i, length)
        }
    }

    private fun bestResult(): Float {
        var best = Float.MAX_VALUE / 2
        for (i in 0 until resultCount) best = min(best, resultCost[i])
        return best
    }

    private fun start(context: GlideContext) {
        val previous = context.previousSyllable
        val previousSyllable =
            if (previous.length == 2 && previous[0] in 'a'..'z' && previous[1] in 'a'..'z') {
                model.syllable(previous[0] - 'a', previous[1] - 'a')
            } else -1
        var previousWord = model.contextOfText(context.previousText)
        if (previousWord < 0 && previousSyllable >= 0) previousWord = model.syllableContext(previousSyllable)
        val pending = context.pendingInitial
        val pendingNode = if (pending in 'a'..'z') model.child(0, pending - 'a') else -1
        val fresh = if (pendingNode < 0) 0f else parameters.ignorePendingCost
        if (pendingNode < 0) startWith(0, -1, 0, fresh, previousSyllable, previousWord)
        else startWith(0, -1, 0, fresh, -1, -1)
        if (pendingNode >= 0) {
            val cost = parameters.completePendingCost - parameters.languageWeight * model.prefixCost(pendingNode)
            startWith(pendingNode, pending - 'a', 1, cost, previousSyllable, previousWord)
        }
    }

    private fun startWith(
        node: Int, letterBefore: Int, position: Int, language: Float, syllableBefore: Int, context: Int
    ) {
        var letters = model.childMask[node] and anchors.startLetters
        while (letters != 0) {
            val letter = Integer.numberOfTrailingZeros(letters)
            letters = letters and (letters - 1)
            scratch.fill(GlideAnchors.UNREACHABLE)
            val start = letter * GlideAnchors.SLOTS
            val end = start + GlideAnchors.SLOTS - 1
            scratch[0] = anchors.cost[start]
            // the first letter may be the only one
            if (anchors.point[end] >= 0) {
                scratch[GlideAnchors.SLOTS - 1] = anchors.cost[start] + anchors.cost[end] +
                        anchors.transition[start * GlideAnchors.COUNT + end]
            }
            add(
                model.child(node, letter), letter, letterBefore, position + 1, 0, -1,
                syllableBefore, context, false, false, language, unlistedCost(context), -1, -1, -1
            )
        }
    }

    private fun unlistedCost(context: Int) =
        if (context < 0) 0f else parameters.languageWeight * parameters.otherPairWeight * model.contextCost(context)

    /** Adds the hypothesis whose trace costs are in [scratch], unless it is too expensive */
    private fun add(
        node: Int, letter: Int, letterBefore: Int, position: Int, auxLetters: Int, auxEntry: Int,
        syllableBefore: Int, context: Int, isNextWord: Boolean, hasWordAux: Boolean,
        language: Float, unlisted: Float, parent: Int, finishedNode: Int, finishedAux: Int
    ) {
        var newUnlisted = unlisted
        var priority = GlideAnchors.UNREACHABLE
        var slots = anchors.slots[letter]
        while (slots != 0) {
            val slot = Integer.numberOfTrailingZeros(slots)
            slots = slots and (slots - 1)
            priority = min(priority, scratch[slot] + anchors.remaining[letter * GlideAnchors.SLOTS + slot])
        }
        if (auxLetters == 0) {
            if (position == 2 && syllableBefore >= 0) {
                val syllable = model.syllable(letterBefore, letter)
                if (syllable >= 0) {
                    newUnlisted += parameters.syllableWeight * parameters.languageWeight *
                            model.bigramCost(syllableBefore, syllable)
                }
            }
            val minContextCost = if (context < 0) {
                newUnlisted
            } else {
                val minPair = max(model.minPairCost(context), MIN_PAIR_PRIORITY_FLOOR)
                min(newUnlisted, parameters.languageWeight * parameters.pairWeight * minPair)
            }
            priority += minContextCost + parameters.languageWeight * model.prefixCost(node)
        }
        priority += language
        if (priority > limit || priority >= GlideAnchors.UNREACHABLE) return
        if (next.size == next.capacity) {
            shrink(next)
            if (priority > limit) return
        }
        val i = next.size++
        next.node[i] = node
        next.letter[i] = letter.toByte()
        next.letterBefore[i] = letterBefore.toByte()
        next.position[i] = position.toByte()
        next.auxLetters[i] = auxLetters.toByte()
        next.auxEntry[i] = auxEntry
        next.syllableBefore[i] = syllableBefore.toShort()
        next.context[i] = context
        next.isNextWord[i] = isNextWord
        next.hasWordAux[i] = hasWordAux
        next.language[i] = language
        next.unlisted[i] = newUnlisted
        next.parent[i] = parent
        next.finishedNode[i] = finishedNode
        next.finishedAux[i] = finishedAux
        System.arraycopy(scratch, 0, next.trace, i * GlideAnchors.SLOTS, GlideAnchors.SLOTS)
        next.priority[i] = priority
    }

    /** Keeps the best hypotheses only, not more than fit into the beam */
    private fun shrink(level: Level) {
        if (level.size == 0) return
        System.arraycopy(level.priority, 0, sorted, 0, level.size)
        Arrays.sort(sorted, 0, level.size)
        limit = min(limit, sorted[0] + parameters.beamWidth)
        if (level.size > beamSize) limit = min(limit, sorted[beamSize - 1])
        var kept = 0
        for (i in 0 until level.size) {
            if (level.priority[i] <= limit && kept < beamSize) {
                if (kept != i) level.move(i, kept)
                kept++
            }
        }
        level.size = kept
    }

    private fun extend(i: Int, length: Int) {
        val level = current
        val trail = trailSize++
        trailParent[trail] = level.parent[i]
        trailLetter[trail] = level.letter[i]
        trailNode[trail] = level.finishedNode[i]
        trailAux[trail] = level.finishedAux[i]
        trailAuxLetters[trail] = level.auxLetters[i]

        val node = level.node[i]
        val letter = level.letter[i].toInt()
        val position = level.position[i].toInt()
        val auxLetters = level.auxLetters[i].toInt()
        val language = level.language[i]
        val isLast = length == MAX_LETTERS
        if (auxLetters == 0 && !isLast) {
            val startsSyllable = position % 2 == 0 && level.isNextWord[i]
            val newLanguage = if (startsSyllable) language + parameters.nextSyllableCost else language
            var letters = model.childMask[node] and anchors.letters
            while (letters != 0) {
                val c = Integer.numberOfTrailingZeros(letters)
                letters = letters and (letters - 1)
                if (!moveTo(i, c)) continue
                add(
                    model.child(node, c), c, letter, position + 1, 0, -1, level.syllableBefore[i].toInt(),
                    level.context[i], level.isNextWord[i], level.hasWordAux[i], newLanguage,
                    level.unlisted[i], trail, -1, -1
                )
            }
        }

        var wordCost = language
        var auxEntry = level.auxEntry[i]
        val syllable: Int
        if (auxLetters == 0) {
            if (!model.isWord(node)) return
            val listed = if (level.context[i] < 0) Float.NaN else model.pairCost(level.context[i], node)
            wordCost += parameters.languageWeight * model.wordCost(node)
            wordCost += if (listed.isNaN()) {
                level.unlisted[i]
            } else {
                val runningAdjustment = if (!level.isNextWord[i] && position >= 4) {
                    parameters.nextSyllableCost * (position / 2 - 1)
                } else 0f
                parameters.languageWeight * parameters.pairWeight * (listed + runningAdjustment)
            }
            syllable = if (position % 2 == 0) model.syllable(level.letterBefore[i].toInt(), letter) else -1
            if (syllable >= 0 && aux != GlideAux.Off && !isLast) {
                var auxCost = if (position == 2) parameters.auxAfterSyllableCost else parameters.auxAfterWordCost
                if (level.isNextWord[i]) auxCost += parameters.auxInPhraseCost
                extendWithAux(i, trail, syllable, wordCost + auxCost + auxCostOfUser)
            }
        } else {
            syllable = level.syllableBefore[i].toInt()
            if (auxLetters == 1) {
                if (!isLast) extendWithSecondAux(i, trail, syllable, language)
                wordCost += parameters.auxOneLetterCost
            }
        }
        val end = level.trace[i * GlideAnchors.SLOTS + GlideAnchors.SLOTS - 1]
        val context = context(i, trail, if (auxLetters == 0) node else -1, syllable)
        val isKnown = auxLetters == 0 && context >= 0
        if (end < GlideAnchors.UNREACHABLE) {
            val endCost = if (isKnown && level.isNextWord[i]) parameters.endWeight * model.endCost(context) else 0f
            addResult(end, wordCost + endCost, trail, node, auxEntry, auxLetters, level.hasWordAux[i])
        }
        if (isLast) return
        if (auxLetters > 0) wordCost += parameters.auxInPhraseCost
        if (isKnown) wordCost += parameters.endWeight * model.moreCost(context)
        val unlisted = unlistedCost(context)
        var letters = model.childMask[0] and anchors.letters
        while (letters != 0) {
            val c = Integer.numberOfTrailingZeros(letters)
            letters = letters and (letters - 1)
            if (!moveTo(i, c)) continue
            add(
                model.child(0, c), c, -1, 1, 0, -1, syllable, context, true, level.hasWordAux[i],
                wordCost + parameters.nextWordCost, unlisted, trail, node, if (auxLetters == 0) -1 else auxEntry
            )
        }
    }

    /**
     * The word that hypothesis [i] has finished, as context of the next one, see [GlideModel.context]. If nothing is
     * known about it, the last two syllables count, then the last one: 粉条 follows 你吃 as often as 吃
     */
    private fun context(i: Int, trail: Int, node: Int, syllable: Int): Int {
        var context = if (node < 0) -1 else model.context(node)
        if (context >= 0) return context
        if (node >= 0 && current.position[i] >= 6) {
            val third = trailParent[trailParent[trail]]
            val word = model.syllableNode(trailLetter[trailParent[third]].toInt(), trailLetter[third].toInt())
            val end = if (word < 0) -1 else {
                model.syllableNode(current.letterBefore[i].toInt(), current.letter[i].toInt(), word)
            }
            if (end >= 0) context = model.context(end)
        }
        return if (context < 0 && syllable >= 0) model.syllableContext(syllable) else context
    }

    private fun extendWithAux(i: Int, trail: Int, syllable: Int, language: Float) {
        val end = model.auxStart[syllable + 1]
        var entry = model.auxStart[syllable]
        val wordAux = current.hasWordAux[i] || current.position[i] > 2
        while (entry < end) {
            // codes with the same first letter are next to each other
            val c = model.auxFirst[entry].toInt()
            var probability = 0.0
            var best = entry
            var bestCost = model.auxScoreCost(entry)
            while (entry < end && model.auxFirst[entry].toInt() == c) {
                val entryCost = model.auxScoreCost(entry)
                probability += exp(-entryCost.toDouble())
                if (entryCost < bestCost) {
                    best = entry
                    bestCost = entryCost
                }
                entry++
            }
            if (!moveTo(i, c, applyAuxRest = true)) continue
            add(
                current.node[i], c, -1, 0, 1, best, syllable, -1, current.isNextWord[i], wordAux,
                language - parameters.languageWeight * ln(probability).toFloat(), 0f, trail, -1, -1
            )
        }
    }

    private fun extendWithSecondAux(i: Int, trail: Int, syllable: Int, language: Float) {
        val first = current.letter[i]
        var probability = 0.0
        for (entry in model.auxStart[syllable] until model.auxStart[syllable + 1]) {
            if (model.auxFirst[entry] == first) probability += exp(-model.auxScoreCost(entry).toDouble())
        }
        val firstCost = -ln(probability).toFloat()
        val lastSyllableLetter = if (current.parent[i] >= 0) trailLetter[current.parent[i]].toInt() else -1
        for (entry in model.auxStart[syllable] until model.auxStart[syllable + 1]) {
            if (model.auxFirst[entry] != first || model.auxSecond[entry] == GlideModel.NO_LETTER) continue
            val c = model.auxSecond[entry].toInt()
            if (!moveTo(i, c)) continue
            val nonSyllableBonus = if (!model.isSyllable(first.toInt(), c) &&
                first.toInt() != lastSyllableLetter && c != first.toInt()
            ) parameters.auxNonSyllableDiscount else 0f
            add(
                current.node[i], c, -1, 0, 2, entry, syllable, -1, current.isNextWord[i], current.hasWordAux[i],
                language + parameters.languageWeight * (model.auxScoreCost(entry) - firstCost) +
                        parameters.auxTwoLettersCost - nonSyllableBonus, 0f, trail, -1, -1
            )
        }
    }

    /**
     * Fills [scratch] with the trace costs of hypothesis [i] after it goes on to letter [to]
     * @return false if there is no way
     */
    private fun moveTo(i: Int, to: Int, applyAuxRest: Boolean = false): Boolean {
        if (anchors.letters ushr to and 1 == 0) return false
        val fromSlot = current.letter[i] * GlideAnchors.SLOTS
        val toSlot = to * GlideAnchors.SLOTS
        // all signs that the key is meant more than once only count once
        val previous = current.parent[i]
        val stays = if (previous < 0 || trailLetter[previous].toInt() != to) anchors.stay else {
            val first = trailParent[previous]
            if (first < 0 || trailLetter[first].toInt() != to) anchors.stayAgain else null
        }
        var reachable = false
        scratch.fill(GlideAnchors.UNREACHABLE)
        var toSlots = anchors.slots[to]
        while (toSlots != 0) {
            val t = Integer.numberOfTrailingZeros(toSlots)
            toSlots = toSlots and (toSlots - 1)
            var best = GlideAnchors.UNREACHABLE
            var fromSlots = anchors.slots[current.letter[i].toInt()]
            while (fromSlots != 0) {
                val f = Integer.numberOfTrailingZeros(fromSlots)
                fromSlots = fromSlots and (fromSlots - 1)
                val before = current.trace[i * GlideAnchors.SLOTS + f]
                if (before >= GlideAnchors.UNREACHABLE) continue
                val restBonus = if (applyAuxRest) anchors.auxRestBonus[fromSlot + f] else 0f
                if (before - restBonus >= best && fromSlot + f != toSlot + t) continue
                val transition = if (stays != null && fromSlot + f == toSlot + t) stays[toSlot + t] else {
                    anchors.transition[(fromSlot + f) * GlideAnchors.COUNT + toSlot + t]
                }
                best = min(best, before - restBonus + transition)
            }
            if (best < GlideAnchors.UNREACHABLE) {
                scratch[t] = best + anchors.cost[toSlot + t]
                reachable = true
            }
        }
        return reachable
    }

    private fun keyHash(trail: Int): Long {
        var h = FNV_OFFSET_BASIS
        var t = trail
        while (t >= 0) {
            val code = (if (trailAuxLetters[t] > 0) 32 else 0) or (trailLetter[t].toInt() and 31)
            h = (h xor code.toLong()) * FNV_PRIME
            t = trailParent[t]
        }
        return h
    }

    private fun sameKeys(a: Int, b: Int): Boolean {
        var ta = a
        var tb = b
        while (ta >= 0 && tb >= 0) {
            if (trailLetter[ta] != trailLetter[tb] ||
                (trailAuxLetters[ta] > 0) != (trailAuxLetters[tb] > 0)
            ) return false
            ta = trailParent[ta]
            tb = trailParent[tb]
        }
        return ta == tb
    }

    private fun keysOf(trail: Int): String {
        keyBuilder.setLength(0)
        var t = trail
        while (t >= 0) {
            keyBuilder.append((if (trailAuxLetters[t] > 0) 'A' else 'a') + trailLetter[t].toInt())
            t = trailParent[t]
        }
        return keyBuilder.reverse().toString()
    }

    private fun addResult(
        traceCost: Float, language: Float, trail: Int, node: Int, aux: Int, auxLetters: Int, hasWordAux: Boolean
    ) {
        val cost = traceCost + language
        if (resultCount == MAX_RESULTS && cost >= resultCost[worstResult]) return
        val hash = keyHash(trail)
        var existing = -1
        for (j in 0 until resultCount) {
            if (resultHash[j] == hash && sameKeys(resultTrail[j], trail)) {
                existing = j
                break
            }
        }
        val i: Int
        if (existing >= 0) {
            if (cost >= resultCost[existing]) return
            i = existing
        } else if (resultCount < MAX_RESULTS) {
            i = resultCount++
        } else {
            i = worstResult
        }
        resultCost[i] = cost
        resultLanguage[i] = language
        resultWordAux[i] = hasWordAux
        resultTrail[i] = trail
        resultNode[i] = node
        resultAux[i] = if (auxLetters == 0) -1 else aux
        resultAuxLetters[i] = auxLetters.toByte()
        resultHash[i] = hash
        if (resultCount == MAX_RESULTS && (existing < 0 || existing == worstResult)) {
            worstResult = 0
            for (j in 1 until MAX_RESULTS) if (resultCost[j] > resultCost[worstResult]) worstResult = j
        }
    }

    /** Writes the letters into [output], returns their number */
    fun letters(result: Int, output: ByteArray): Int {
        var count = 0
        var trail = resultTrail[result]
        while (trail >= 0) {
            output[count++] = trailLetter[trail]
            trail = trailParent[trail]
        }
        output.reverse(0, count)
        return count
    }

    /** Bit mask of the [letters] of a result that are the last ones before auxiliary letters */
    fun lettersBeforeAux(result: Int): Int {
        var mask = 0
        var trail = resultTrail[result]
        while (trail >= 0) {
            // letters come from the last to the first one, so that the first letter ends up at bit 0
            mask = mask shl 1
            if (trailAuxLetters[trail].toInt() == 1) mask = mask or 1
            trail = trailParent[trail]
        }
        // up to here these are the first auxiliary letters
        return mask ushr 1
    }

    fun keys(result: Int): String = keysOf(resultTrail[result])

    /** Texts of the words of a result, in order */
    fun words(result: Int): List<String> {
        val words = ArrayList<String>()
        words += text(resultNode[result], resultAux[result])
        var trail = resultTrail[result]
        while (trail >= 0) {
            if (trailNode[trail] >= 0) words += text(trailNode[trail], trailAux[trail])
            trail = trailParent[trail]
        }
        words.reverse()
        return words
    }

    /** Keys of each word of a result, in order. Their joined text is [keys]. */
    fun wordKeys(result: Int): List<String> {
        val words = ArrayList<String>()
        val builder = StringBuilder()
        var trail = resultTrail[result]
        while (trail >= 0) {
            builder.append((if (trailAuxLetters[trail] > 0) 'A' else 'a') + trailLetter[trail].toInt())
            // the first letter of a word knows the word before it
            if (trailNode[trail] >= 0 || trailParent[trail] < 0) {
                words += builder.reverse().toString()
                builder.setLength(0)
            }
            trail = trailParent[trail]
        }
        words.reverse()
        return words
    }

    private fun text(node: Int, aux: Int): String {
        val text = model.text(node)
        return if (aux < 0) text else text.dropLast(1) + model.auxText(aux)
    }

    companion object {
        /** including auxiliary letters */
        const val MAX_LETTERS = 20
        const val MAX_RESULTS = 128
        private const val MIN_PAIR_PRIORITY_FLOOR = -1.5f
        private const val FNV_OFFSET_BASIS = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L
    }
}
