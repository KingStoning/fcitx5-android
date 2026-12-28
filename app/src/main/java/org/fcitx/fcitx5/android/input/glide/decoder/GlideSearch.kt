/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.min

/**
 * Beam search, letter by letter, for words whose keys can be found along the trace in the right order
 */
internal class GlideSearch(private val model: GlideModel, private val parameters: GlideParameters) {

    /** Hypotheses with the same number of letters */
    private class Level(val capacity: Int) {
        var size = 0
        /** Position in the trie, for auxiliary letters the word or prefix before them */
        val node = IntArray(capacity)
        val letter = ByteArray(capacity)
        /** Letter before [letter], also when it was typed before the trace, or -1 */
        val letterBefore = ByteArray(capacity)
        /** Letters since the start of the word */
        val position = ByteArray(capacity)
        /** Number of auxiliary letters at the current position (0, 1, or 2) */
        val auxLetters = ByteArray(capacity)
        val auxEntry = IntArray(capacity)
        /** Last syllable before the current word (or the syllable being disambiguated during aux), or -1 */
        val syllableBefore = ShortArray(capacity)
        /** The word before the current one, see [GlideModel.context], or -1 */
        val context = IntArray(capacity)
        /** Whether positive anti-collocation [GlideModel.pairCost] values from [context] apply */
        val contextAllowPositivePair = BooleanArray(capacity)
        /** The current word is not the first one of the trace */
        val isNextWord = BooleanArray(capacity)
        /** Currently emitting 1 or 2 inline auxiliary letters inside an unfinished multi-syllable word */
        val inWordAux = BooleanArray(capacity)
        /** The current word already contains an inline auxiliary code on an earlier syllable */
        val wordHasInlineAux = BooleanArray(capacity)
        /** Any auxiliary letter has appeared anywhere in this hypothesis */
        val hasAux = BooleanArray(capacity)
        /** Number of words in this hypothesis so far */
        val wordCount = ByteArray(capacity)
        /** Language cost without the unfinished word */
        val language = FloatArray(capacity)
        /** Added to it when the unfinished word is not listed among those that follow [context] */
        val unlisted = FloatArray(capacity)
        /** In-word auxiliary cost paid during search, refunded when the finished word is verified */
        val inWordAuxPaid = FloatArray(capacity)
        /** Index in the trail of the hypothesis this one extends */
        val parent = IntArray(capacity)
        /** Node of the word that was finished before [letter], or -1 */
        val finishedNode = IntArray(capacity)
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
            contextAllowPositivePair[to] = contextAllowPositivePair[from]
            isNextWord[to] = isNextWord[from]
            inWordAux[to] = inWordAux[from]
            wordHasInlineAux[to] = wordHasInlineAux[from]
            hasAux[to] = hasAux[from]
            wordCount[to] = wordCount[from]
            language[to] = language[from]
            unlisted[to] = unlisted[from]
            inWordAuxPaid[to] = inWordAuxPaid[from]
            parent[to] = parent[from]
            finishedNode[to] = finishedNode[from]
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
    private val trailAuxLetters = ByteArray(trailCapacity)
    private val trailInlineAux = IntArray(trailCapacity)
    private val trailHash = LongArray(trailCapacity)
    private var trailSize = 0

    // Finished results, unordered, deduplicated by key sequence
    var resultCount = 0
        private set
    val resultCost = FloatArray(MAX_RESULTS)
    /** The part of the cost that does not come from the trace, without weight */
    val resultLanguage = FloatArray(MAX_RESULTS)
    /** True if any auxiliary letter appears anywhere in the result */
    val resultHasAux = BooleanArray(MAX_RESULTS)
    private val resultWordCount = ByteArray(MAX_RESULTS)
    private val resultTrail = IntArray(MAX_RESULTS)
    private val resultNode = IntArray(MAX_RESULTS)
    private val resultHash = LongArray(MAX_RESULTS)
    private val keyBuilder = StringBuilder(MAX_LETTERS)
    private var worstResult = 0

    private val scratch = FloatArray(GlideAnchors.SLOTS)
    private lateinit var anchors: GlideAnchors
    private var aux = GlideAux.Off
    private var auxCostOfUser = 0f
    private var pendingInitialLetter = -1

    // Per-hypothesis slot summary, precomputed at the start of extend()
    private var activeFromSlots = 0
    private var activeFromNonEnd = 0
    private var minTrace = GlideAnchors.UNREACHABLE
    private var minTraceWithRest = GlideAnchors.UNREACHABLE
    private var minFromPoint = Int.MAX_VALUE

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
        pendingInitialLetter = if (pendingNode >= 0) pending - 'a' else -1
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
                syllableBefore, context, true, false, false, false, false, 1,
                language, unlistedCost(context), 0f, -1, -1
            )
        }
    }

    private fun unlistedCost(context: Int) =
        if (context < 0) 0f else parameters.languageWeight * parameters.otherPairWeight * model.contextCost(context)

    /** Adds the hypothesis whose trace costs are in [scratch], unless it is too expensive */
    private fun add(
        node: Int, letter: Int, letterBefore: Int, position: Int, auxLetters: Int, auxEntry: Int,
        syllableBefore: Int, context: Int, contextAllowPositivePair: Boolean, isNextWord: Boolean, inWordAux: Boolean,
        wordHasInlineAux: Boolean, hasAux: Boolean, wordCount: Int,
        language: Float, unlisted: Float, inWordAuxPaid: Float, parent: Int, finishedNode: Int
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
            priority += newUnlisted + parameters.languageWeight * model.prefixCost(node)
        } else if (inWordAux) {
            priority += newUnlisted + parameters.languageWeight * model.minChildPrefixCost(node)
        }
        priority += language
        if (!(priority <= limit && priority < GlideAnchors.UNREACHABLE)) return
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
        next.contextAllowPositivePair[i] = contextAllowPositivePair
        next.isNextWord[i] = isNextWord
        next.inWordAux[i] = inWordAux
        next.wordHasInlineAux[i] = wordHasInlineAux
        next.hasAux[i] = hasAux
        next.wordCount[i] = wordCount.toByte()
        next.language[i] = language
        next.unlisted[i] = newUnlisted
        next.inWordAuxPaid[i] = inWordAuxPaid
        next.parent[i] = parent
        next.finishedNode[i] = finishedNode
        System.arraycopy(scratch, 0, next.trace, i * GlideAnchors.SLOTS, GlideAnchors.SLOTS)
        next.priority[i] = priority
    }

    /** Keeps the best hypotheses only, not more than fit into the beam */
    private fun shrink(level: Level) {
        val size = level.size
        if (size == 0) return
        val priorities = level.priority
        if (size <= beamSize) {
            var minP = priorities[0]
            var maxP = minP
            for (i in 1 until size) {
                val p = priorities[i]
                if (p < minP) minP = p
                if (p > maxP) maxP = p
            }
            limit = min(limit, minP + parameters.beamWidth)
            if (maxP <= limit) return
            var kept = 0
            for (i in 0 until size) {
                if (priorities[i] <= limit) {
                    if (kept != i) level.move(i, kept)
                    kept++
                }
            }
            level.size = kept
            return
        }
        var minP = priorities[0]
        sorted[0] = minP
        for (i in 1 until size) {
            val p = priorities[i]
            sorted[i] = p
            if (p < minP) minP = p
        }
        val kth = quickselect(sorted, size, beamSize - 1)
        limit = min(limit, min(minP + parameters.beamWidth, kth))
        var kept = 0
        for (i in 0 until size) {
            if (priorities[i] <= limit && kept < beamSize) {
                if (kept != i) level.move(i, kept)
                kept++
            }
        }
        level.size = kept
    }

    /** Iterative Quickselect (median-of-three pivot + insertion sort for small ranges) returning the [k]-th smallest */
    private fun quickselect(a: FloatArray, n: Int, k: Int): Float {
        var lo = 0
        var hi = n - 1
        while (hi - lo > 16) {
            val mid = (lo + hi) ushr 1
            if (a[mid] < a[lo]) {
                val t = a[lo]; a[lo] = a[mid]; a[mid] = t
            }
            if (a[hi] < a[lo]) {
                val t = a[lo]; a[lo] = a[hi]; a[hi] = t
            }
            if (a[hi] < a[mid]) {
                val t = a[mid]; a[mid] = a[hi]; a[hi] = t
            }
            val pivot = a[mid]
            a[mid] = a[lo + 1]
            a[lo + 1] = pivot
            var i = lo + 1
            var j = hi
            while (true) {
                do { i++ } while (a[i] < pivot)
                do { j-- } while (a[j] > pivot)
                if (i >= j) break
                val t = a[i]; a[i] = a[j]; a[j] = t
            }
            a[lo + 1] = a[j]
            a[j] = pivot
            when {
                j == k -> return pivot
                j < k -> lo = j + 1
                else -> hi = j - 1
            }
        }
        for (p in lo + 1..hi) {
            val v = a[p]
            var q = p - 1
            while (q >= lo && a[q] > v) {
                a[q + 1] = a[q]
                q--
            }
            a[q + 1] = v
        }
        return a[k]
    }

    private fun extend(i: Int, length: Int) {
        val level = current
        val trail = trailSize++
        val parent = level.parent[i]
        val letter = level.letter[i].toInt()
        val auxLetters = level.auxLetters[i].toInt()
        trailParent[trail] = parent
        trailLetter[trail] = level.letter[i]
        trailNode[trail] = level.finishedNode[i]
        trailAuxLetters[trail] = level.auxLetters[i]
        trailInlineAux[trail] = if (auxLetters > 0) level.auxEntry[i] else -1
        val encodedKey = (if (auxLetters > 0) 32 else 0) or (letter and 31)
        trailHash[trail] = ((if (parent < 0) FNV_OFFSET_BASIS else trailHash[parent]) xor encodedKey.toLong()) *
                FNV_PRIME

        val fromSlot = letter * GlideAnchors.SLOTS
        val traceBase = i * GlideAnchors.SLOTS
        val endSlot = GlideAnchors.SLOTS - 1
        var active = 0
        var minT = GlideAnchors.UNREACHABLE
        var minTR = GlideAnchors.UNREACHABLE
        var fromSlots = anchors.slots[letter]
        while (fromSlots != 0) {
            val f = Integer.numberOfTrailingZeros(fromSlots)
            fromSlots = fromSlots and (fromSlots - 1)
            val t = level.trace[traceBase + f]
            if (t < GlideAnchors.UNREACHABLE) {
                active = active or (1 shl f)
                if (f != endSlot) {
                    if (t < minT) minT = t
                    val tr = t - anchors.auxRestBonus[fromSlot + f]
                    if (tr < minTR) minTR = tr
                }
            }
        }
        activeFromSlots = active
        val nonEnd = active and (1 shl endSlot).inv()
        activeFromNonEnd = nonEnd
        minTrace = minT
        minTraceWithRest = minTR
        minFromPoint = if (nonEnd != 0) anchors.point[fromSlot + Integer.numberOfTrailingZeros(nonEnd)] else Int.MAX_VALUE

        val node = level.node[i]
        val position = level.position[i].toInt()
        val language = level.language[i]
        val isLast = length == MAX_LETTERS

        if (level.inWordAux[i]) {
            val auxSyllable = level.syllableBefore[i].toInt()
            if (auxLetters == 1 && length + 2 <= MAX_LETTERS) {
                extendWithSecondInWordAux(i, trail, auxSyllable, language)
            }
            if (!isLast) {
                val resumeLanguage = language +
                        (if (auxLetters == 1) parameters.auxOneLetterCost else 0f) +
                        (if (level.isNextWord[i]) parameters.nextSyllableCost else 0f)
                val unlisted = level.unlisted[i]
                val paid = level.inWordAuxPaid[i]
                var letters = model.childMask[node] and anchors.letters
                if (nonEnd == 0) letters = letters and (1 shl letter)
                while (letters != 0) {
                    val c = Integer.numberOfTrailingZeros(letters)
                    letters = letters and (letters - 1)
                    val child = model.child(node, c)
                    if (c != letter &&
                        minT + anchors.minCostRemaining[c] + resumeLanguage + unlisted +
                        parameters.languageWeight * model.prefixCost(child) > limit + PREPRUNE_EPS
                    ) continue
                    if (!moveTo(i, c)) continue
                    add(
                        child, c, -1, position + 1, 0, -1, -1,
                        level.context[i], level.contextAllowPositivePair[i], level.isNextWord[i], false, true, true,
                        level.wordCount[i].toInt(), resumeLanguage, unlisted, paid, trail, -1
                    )
                }
            }
            return
        }

        if (auxLetters == 0 && !isLast) {
            val startsSyllable = position % 2 == 0 && level.isNextWord[i]
            val newLanguage = if (startsSyllable) language + parameters.nextSyllableCost else language
            val syllableBefore = level.syllableBefore[i].toInt()
            val unlisted = level.unlisted[i]
            val checkBigram = position == 1 && syllableBefore >= 0
            val paid = level.inWordAuxPaid[i]
            var letters = model.childMask[node] and anchors.letters
            if (nonEnd == 0) letters = letters and (1 shl letter)
            while (letters != 0) {
                val c = Integer.numberOfTrailingZeros(letters)
                letters = letters and (letters - 1)
                val child = model.child(node, c)
                if (c != letter) {
                    val nextUnlisted = if (checkBigram) {
                        val s = model.syllable(letter, c)
                        if (s >= 0) {
                            unlisted + parameters.syllableWeight * parameters.languageWeight *
                                    model.bigramCost(syllableBefore, s)
                        } else unlisted
                    } else unlisted
                    if (minT + anchors.minCostRemaining[c] + newLanguage + nextUnlisted +
                        parameters.languageWeight * model.prefixCost(child) > limit + PREPRUNE_EPS
                    ) continue
                }
                if (!moveTo(i, c)) continue
                add(
                    child, c, letter, position + 1, 0, -1, syllableBefore,
                    level.context[i], level.contextAllowPositivePair[i], level.isNextWord[i], false,
                    level.wordHasInlineAux[i], level.hasAux[i],
                    level.wordCount[i].toInt(), newLanguage, unlisted, paid, trail, -1
                )
            }
        }

        var wordCost = language
        val syllable: Int
        if (auxLetters == 0) {
            val prevLetter = level.letterBefore[i].toInt()
            syllable = if (position % 2 == 0 && prevLetter >= 0) model.syllable(prevLetter, letter) else -1
            if (syllable >= 0 && aux != GlideAux.Off && !isLast && model.childMask[node] != 0 &&
                !level.wordHasInlineAux[i] && !level.hasAux[i] && length + 2 <= MAX_LETTERS
            ) {
                extendWithInWordAux(i, trail, syllable, language + parameters.auxInWordCost + auxCostOfUser)
            }
            if (!model.isWord(node)) return
            if (level.wordHasInlineAux[i]) {
                val matchDelta = wordAuxMatchCostForTrail(node, trail)
                if (matchDelta.isNaN()) return
                wordCost += if (matchDelta < 0f) {
                    parameters.auxNonPrimaryWordCost
                } else {
                    (parameters.auxInWordVerifiedCost - level.inWordAuxPaid[i]) +
                            parameters.languageWeight * matchDelta * WORD_AUX_DELTA_SCALE
                }
            }
            val rawListed = if (level.context[i] < 0) Float.NaN else model.pairCost(level.context[i], node)
            val listed = if (!rawListed.isNaN() && !level.contextAllowPositivePair[i]) min(rawListed, 0f) else rawListed
            wordCost += parameters.languageWeight * model.wordCost(node)
            wordCost += if (listed.isNaN()) {
                level.unlisted[i]
            } else {
                parameters.languageWeight * parameters.pairWeight * listed
            }
            if (syllable >= 0 && aux != GlideAux.Off && !isLast && !level.wordHasInlineAux[i] && !level.hasAux[i]) {
                var auxCost = if (position == 2) parameters.auxAfterSyllableCost else parameters.auxAfterWordCost
                if (level.isNextWord[i]) auxCost += parameters.auxInPhraseCost
                extendWithAux(i, trail, syllable, wordCost + auxCost + auxCostOfUser)
            }
        } else {
            syllable = level.syllableBefore[i].toInt()
            if (auxLetters == 1) {
                if (!isLast) extendWithSecondAux(i, trail, syllable, language)
                wordCost += parameters.auxOneLetterCost
                if (position >= 4) {
                    val match1 = model.wordAuxMatchCost(node, position / 2 - 1, syllable, letter, -1)
                    if (match1.isNaN()) return
                    if (match1 >= 0f) {
                        wordCost += parameters.languageWeight * match1 * WORD_AUX_DELTA_SCALE
                        if (!model.hasWordHomophones) wordCost -= parameters.auxVerifiedWordDiscount
                    }
                }
            }
        }
        val end = level.trace[traceBase + endSlot]
        val resolvedContext: Int
        val allowPositivePair: Boolean
        if (auxLetters == 0) {
            resolvedContext = context(i, trail, node, syllable)
            allowPositivePair = !level.wordHasInlineAux[i]
        } else if (position >= 4) {
            resolvedContext = context(i, trail, node, syllable)
            allowPositivePair = false
        } else if (syllable >= 0) {
            val aux1: Int
            val aux2: Int
            if (auxLetters == 1) {
                aux1 = letter
                aux2 = -1
            } else {
                aux1 = if (parent >= 0) trailLetter[parent].toInt() else -1
                aux2 = letter
            }
            val entryCtx = model.auxEntryContext(syllable, aux1, aux2)
            val isPrimary = model.isPrimaryAuxEntry(syllable, aux1, aux2)
            resolvedContext = if (entryCtx >= 0) {
                entryCtx
            } else if (isPrimary) {
                context(i, trail, node, syllable)
            } else {
                -1
            }
            allowPositivePair = entryCtx >= 0 || isPrimary
        } else {
            resolvedContext = -1
            allowPositivePair = false
        }
        val isKnown = resolvedContext >= 0 && (auxLetters == 0 || allowPositivePair)
        if (end < GlideAnchors.UNREACHABLE) {
            val endCost = if (isKnown && level.isNextWord[i]) parameters.endWeight * model.endCost(resolvedContext) else 0f
            addResult(end, wordCost + endCost, trail, node, level.hasAux[i], level.wordCount[i].toInt())
        }
        if (isLast) return
        if (!level.isNextWord[i]) {
            if (level.wordHasInlineAux[i]) wordCost += parameters.auxInWordPhraseCost
            else if (auxLetters > 0) {
                wordCost += parameters.auxBeforeNextWordCost +
                        if (auxLetters == 1 && position == 2) parameters.auxOneBeforeNextWordExtra else 0f
            }
        }
        if (isKnown) wordCost += parameters.endWeight * model.moreCost(resolvedContext)
        val unlisted = unlistedCost(resolvedContext)
        val nextWordLang = wordCost + parameters.nextWordCost
        var letters = model.childMask[0] and anchors.letters
        if (nonEnd == 0) letters = letters and (1 shl letter)
        while (letters != 0) {
            val c = Integer.numberOfTrailingZeros(letters)
            letters = letters and (letters - 1)
            val child = model.child(0, c)
            if (c != letter &&
                minT + anchors.minCostRemaining[c] + nextWordLang + unlisted +
                parameters.languageWeight * model.prefixCost(child) > limit + PREPRUNE_EPS
            ) continue
            if (!moveTo(i, c)) continue
            add(
                child, c, -1, 1, 0, -1, syllable, resolvedContext, allowPositivePair, true, false, false,
                level.hasAux[i], level.wordCount[i].toInt() + 1,
                nextWordLang, unlisted, 0f, trail, node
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
            // Skip past the last syllable's 2 lowercase letters and any auxiliary letters
            var t = trail
            var skipped = 0
            var lastSecond = -1
            var lastFirst = -1
            while (t >= 0 && skipped < 2) {
                if (trailAuxLetters[t].toInt() == 0) {
                    if (skipped == 0) lastSecond = trailLetter[t].toInt()
                    else lastFirst = trailLetter[t].toInt()
                    skipped++
                }
                t = trailParent[t]
            }
            while (t >= 0 && trailAuxLetters[t].toInt() > 0) t = trailParent[t]
            val second = if (t >= 0) trailLetter[t].toInt() else -1
            if (t >= 0) t = trailParent[t]
            while (t >= 0 && trailAuxLetters[t].toInt() > 0) t = trailParent[t]
            val first = if (t >= 0) trailLetter[t].toInt() else -1
            val word = if (first >= 0 && second >= 0) model.syllableNode(first, second) else -1
            val end = if (word < 0 || lastFirst < 0 || lastSecond < 0) -1 else {
                model.syllableNode(lastFirst, lastSecond, word)
            }
            if (end >= 0) context = model.context(end)
        }
        return if (context < 0 && syllable >= 0) model.syllableContext(syllable) else context
    }

    private fun twoAuxDiscount(node: Int, first: Int, second: Int, lastSyllableLetter: Int): Float {
        if (first == lastSyllableLetter || second == first) return 0f
        if (!model.isSyllable(first, second)) return parameters.auxNonSyllableDiscount
        val combined = model.syllableNode(first, second, node)
        return if (combined < 0 || !model.isWord(combined)) parameters.auxNonWordDiscount else 0f
    }

    private fun extendWithAux(i: Int, trail: Int, syllable: Int, baseLanguage: Float) {
        val node = current.node[i]
        val position = current.position[i].toInt()
        val isMultiSyl = position >= 4
        val sylIdx = position / 2 - 1
        val fromLetter = current.letter[i].toInt()
        val useWordHomophones = isMultiSyl && model.hasWordHomophones
        val rawMask = if (isMultiSyl) model.wordAuxFirstMask(node, sylIdx, syllable) else model.auxFirstMask(syllable)
        var mask = rawMask and anchors.letters
        if (activeFromNonEnd == 0) mask = mask and (1 shl fromLetter)
        while (mask != 0) {
            val c = Integer.numberOfTrailingZeros(mask)
            mask = mask and (mask - 1)
            val candLang = if (useWordHomophones) {
                baseLanguage
            } else {
                baseLanguage + parameters.languageWeight * model.auxFirstCost(syllable, c)
            }
            if (c != fromLetter &&
                minTraceWithRest + anchors.minCostRemaining[c] + candLang > limit + PREPRUNE_EPS
            ) continue
            if (!moveTo(i, c, applyAuxRest = true)) continue
            add(
                node, c, -1, position, 1, model.auxFirstBest(syllable, c), syllable, -1, false,
                current.isNextWord[i], false, false, true, current.wordCount[i].toInt(),
                candLang, 0f, 0f, trail, -1
            )
        }
    }

    private fun extendWithSecondAux(i: Int, trail: Int, syllable: Int, language: Float) {
        val first = current.letter[i].toInt()
        val node = current.node[i]
        val position = current.position[i].toInt()
        val isMultiSyl = position >= 4
        val useWordHomophones = isMultiSyl && model.hasWordHomophones
        val baseLanguage = if (useWordHomophones) {
            language
        } else {
            language - parameters.languageWeight * model.auxFirstCost(syllable, first)
        }
        val prevTrail = current.parent[i]
        val lastSyllableLetter = if (prevTrail >= 0) trailLetter[prevTrail].toInt() else -1
        val sylIdx = position / 2 - 1
        val start = model.auxFirstRangeStart(syllable, first)
        if (start < 0) return
        val end = model.auxStart[syllable + 1]
        for (entry in start until end) {
            if (model.auxFirst[entry].toInt() != first) break
            val second = model.auxSecond[entry]
            if (second == GlideModel.NO_LETTER) continue
            val c = second.toInt()
            if (anchors.letters ushr c and 1 == 0) continue
            if (c != first && activeFromNonEnd == 0) continue
            val candLang: Float
            if (useWordHomophones) {
                val match2 = model.wordAuxMatchCost(node, sylIdx, syllable, first, c)
                if (match2.isNaN()) continue
                candLang = baseLanguage +
                        (if (match2 >= 0f) parameters.languageWeight * match2 * WORD_AUX_DELTA_SCALE else 0f) +
                        parameters.auxTwoLettersCost
            } else {
                var wordAuxAdjust = 0f
                if (isMultiSyl) {
                    val match2 = model.wordAuxMatchCost(node, sylIdx, syllable, first, c)
                    if (match2.isNaN()) continue
                    if (match2 >= 0f) {
                        wordAuxAdjust = parameters.languageWeight * match2 * WORD_AUX_DELTA_SCALE -
                                parameters.auxVerifiedWordDiscount
                    }
                }
                val discount = twoAuxDiscount(node, first, c, lastSyllableLetter)
                candLang = baseLanguage + parameters.languageWeight * model.auxScoreCost(entry) +
                        parameters.auxTwoLettersCost - discount + wordAuxAdjust
            }
            if (c != first && minTrace + anchors.minCostRemaining[c] + candLang > limit + PREPRUNE_EPS) continue
            if (!moveTo(i, c)) continue
            add(
                node, c, -1, position, 2, entry, syllable, -1, false,
                current.isNextWord[i], false, false, true, current.wordCount[i].toInt(),
                candLang, 0f, 0f, trail, -1
            )
        }
    }

    private fun extendWithInWordAux(i: Int, trail: Int, syllable: Int, baseLanguage: Float) {
        val node = current.node[i]
        val position = current.position[i].toInt()
        val fromLetter = current.letter[i].toInt()
        val base = if (current.isNextWord[i]) baseLanguage + parameters.auxInWordPhraseCost else baseLanguage
        val unlisted = current.unlisted[i]
        val childPref = parameters.languageWeight * model.minChildPrefixCost(node)
        var mask = model.inWordAuxFirstMask(node, position / 2 - 1, syllable) and anchors.letters
        if (activeFromNonEnd == 0) mask = mask and (1 shl fromLetter)
        while (mask != 0) {
            val c = Integer.numberOfTrailingZeros(mask)
            mask = mask and (mask - 1)
            val firstCost = parameters.languageWeight * model.auxFirstCost(syllable, c)
            val candLang = base + firstCost
            if (c != fromLetter &&
                minTraceWithRest + anchors.minCostRemaining[c] + candLang + unlisted + childPref > limit + PREPRUNE_EPS
            ) continue
            if (!moveTo(i, c, applyAuxRest = true)) continue
            add(
                node, c, -1, position, 1, model.auxFirstBest(syllable, c), syllable,
                current.context[i], current.contextAllowPositivePair[i], current.isNextWord[i], true, false, true,
                current.wordCount[i].toInt(), candLang, unlisted, parameters.auxInWordCost + firstCost, trail, -1
            )
        }
    }

    private fun extendWithSecondInWordAux(i: Int, trail: Int, syllable: Int, language: Float) {
        val first = current.letter[i].toInt()
        val baseLanguage = language - parameters.languageWeight * model.auxFirstCost(syllable, first)
        val node = current.node[i]
        val position = current.position[i].toInt()
        val unlisted = current.unlisted[i]
        val childPref = parameters.languageWeight * model.minChildPrefixCost(node)
        val start = model.auxFirstRangeStart(syllable, first)
        if (start < 0) return
        val end = model.auxStart[syllable + 1]
        for (entry in start until end) {
            if (model.auxFirst[entry].toInt() != first) break
            val second = model.auxSecond[entry]
            if (second == GlideModel.NO_LETTER) continue
            val c = second.toInt()
            if (anchors.letters ushr c and 1 == 0) continue
            if (c != first && activeFromNonEnd == 0) continue
            val scoreCost = parameters.languageWeight * model.auxScoreCost(entry)
            val candLang = baseLanguage + scoreCost + parameters.auxTwoLettersCost + parameters.auxInWordTwoExtraCost
            if (c != first &&
                minTrace + anchors.minCostRemaining[c] + candLang + unlisted + childPref > limit + PREPRUNE_EPS
            ) continue
            if (!moveTo(i, c)) continue
            add(
                node, c, -1, position, 2, entry, syllable,
                current.context[i], current.contextAllowPositivePair[i], current.isNextWord[i], true, false, true,
                current.wordCount[i].toInt(), candLang, unlisted, parameters.auxInWordCost + scoreCost, trail, -1
            )
        }
    }

    /**
     * Fills [scratch] with the trace costs of hypothesis [i] after it goes on to letter [to]
     * @return false if there is no way
     */
    private fun moveTo(i: Int, to: Int, applyAuxRest: Boolean = false): Boolean {
        if (anchors.letters ushr to and 1 == 0) return false
        val fromLetter = current.letter[i].toInt()
        val fromSlot = fromLetter * GlideAnchors.SLOTS
        val toSlot = to * GlideAnchors.SLOTS
        val traceBase = i * GlideAnchors.SLOTS
        var reachable = false
        if (fromLetter != to) {
            if (activeFromNonEnd == 0) return false
            var toSlots = anchors.slots[to] and 1.inv()
            if (toSlots == 0) return false
            scratch.fill(GlideAnchors.UNREACHABLE)
            if (!applyAuxRest) {
                while (toSlots != 0) {
                    val t = Integer.numberOfTrailingZeros(toSlots)
                    toSlots = toSlots and (toSlots - 1)
                    val toIndex = toSlot + t
                    val toPoint = anchors.point[toIndex]
                    if (toPoint < minFromPoint) continue
                    var best = GlideAnchors.UNREACHABLE
                    var fromSlots = activeFromNonEnd
                    while (fromSlots != 0) {
                        val f = Integer.numberOfTrailingZeros(fromSlots)
                        fromSlots = fromSlots and (fromSlots - 1)
                        if (anchors.point[fromSlot + f] > toPoint) break
                        val before = current.trace[traceBase + f]
                        if (before >= best) continue
                        val value = before + anchors.transition[(fromSlot + f) * GlideAnchors.COUNT + toIndex]
                        if (value < best) best = value
                    }
                    if (best < GlideAnchors.UNREACHABLE) {
                        scratch[t] = best + anchors.cost[toIndex]
                        reachable = true
                    }
                }
            } else {
                while (toSlots != 0) {
                    val t = Integer.numberOfTrailingZeros(toSlots)
                    toSlots = toSlots and (toSlots - 1)
                    val toIndex = toSlot + t
                    val toPoint = anchors.point[toIndex]
                    if (toPoint < minFromPoint) continue
                    var best = GlideAnchors.UNREACHABLE
                    var fromSlots = activeFromNonEnd
                    while (fromSlots != 0) {
                        val f = Integer.numberOfTrailingZeros(fromSlots)
                        fromSlots = fromSlots and (fromSlots - 1)
                        if (anchors.point[fromSlot + f] > toPoint) break
                        val adjusted = current.trace[traceBase + f] - anchors.auxRestBonus[fromSlot + f]
                        if (adjusted >= best) continue
                        val value = adjusted + anchors.transition[(fromSlot + f) * GlideAnchors.COUNT + toIndex]
                        if (value < best) best = value
                    }
                    if (best < GlideAnchors.UNREACHABLE) {
                        scratch[t] = best + anchors.cost[toIndex]
                        reachable = true
                    }
                }
            }
        } else {
            if (activeFromSlots == 0) return false
            var toSlots = anchors.slots[to]
            scratch.fill(GlideAnchors.UNREACHABLE)
            // all signs that the key is meant more than once only count once
            val previous = current.parent[i]
            val stays = if (previous < 0 || trailLetter[previous].toInt() != to) anchors.stay else {
                val first = trailParent[previous]
                if (first < 0 || trailLetter[first].toInt() != to) anchors.stayAgain else null
            }
            while (toSlots != 0) {
                val t = Integer.numberOfTrailingZeros(toSlots)
                toSlots = toSlots and (toSlots - 1)
                val toIndex = toSlot + t
                val toPoint = anchors.point[toIndex]
                var best = GlideAnchors.UNREACHABLE
                var fromSlots = activeFromSlots
                while (fromSlots != 0) {
                    val f = Integer.numberOfTrailingZeros(fromSlots)
                    fromSlots = fromSlots and (fromSlots - 1)
                    if (anchors.point[fromSlot + f] > toPoint) break
                    val before = current.trace[traceBase + f]
                    val restBonus = if (applyAuxRest) anchors.auxRestBonus[fromSlot + f] else 0f
                    val adjusted = before - restBonus
                    if (adjusted >= best && f != t) continue
                    val transition = if (stays != null && f == t) stays[toIndex] else {
                        anchors.transition[(fromSlot + f) * GlideAnchors.COUNT + toIndex]
                    }
                    if (transition >= GlideAnchors.UNREACHABLE) continue
                    val value = adjusted + transition
                    if (value < best) best = value
                }
                if (best < GlideAnchors.UNREACHABLE) {
                    scratch[t] = best + anchors.cost[toIndex]
                    reachable = true
                }
            }
        }
        return reachable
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
        traceCost: Float, language: Float, trail: Int, node: Int, hasAux: Boolean, wordCount: Int
    ) {
        val cost = traceCost + language
        if (resultCount == MAX_RESULTS && cost >= resultCost[worstResult]) return
        val hash = trailHash[trail]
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
        resultHasAux[i] = hasAux
        resultWordCount[i] = wordCount.toByte()
        resultTrail[i] = trail
        resultNode[i] = node
        resultHash[i] = hash
        if (resultCount == MAX_RESULTS && (existing < 0 || existing == worstResult)) {
            worstResult = 0
            for (j in 1 until MAX_RESULTS) if (resultCost[j] > resultCost[worstResult]) worstResult = j
        }
    }

    /** Number of words in a result (O(1), zero allocations) */
    fun wordCount(result: Int): Int = resultWordCount[result].toInt()

    /**
     * Zero-allocation structural analysis of [result] matching [wordKeys] and [words] on 2-letter syllable lexicons.
     * Writes `[charLen, aux1Count, aux2Count, auxAfterSylCount, wordFinalAuxCount, inlineAuxCount, auxBeforeNextWordCount]`
     * into `out[0..6]`.
     */
    fun analyzeResultStats(result: Int, keyLen: Int, out: IntArray) {
        if (!resultHasAux[result]) {
            val totalLower = keyLen + if (keyLen % 2 == 1 && pendingInitialLetter >= 0) 1 else 0
            out[0] = if (totalLower >= 2) totalLower ushr 1 else 1
            out[1] = 0
            out[2] = 0
            out[3] = 0
            out[4] = 0
            out[5] = 0
            out[6] = 0
            return
        }
        val totalWords = resultWordCount[result].toInt()
        var totalLower = 0
        var aux1 = 0
        var aux2 = 0
        var auxAfterSyl = 0
        var wordFinalAux = 0
        var inlineAux = 0
        var auxBeforeNextWord = 0

        var curUpper = 0
        var curLower = 0
        var curEndsWithAux = false
        var curStarted = false

        var t = resultTrail[result]
        while (t >= 0) {
            val isAux = trailAuxLetters[t] > 0
            if (!curStarted) {
                curStarted = true
                curEndsWithAux = isAux
            }
            if (isAux) {
                curUpper++
            } else {
                curLower++
                totalLower++
            }
            val parent = trailParent[t]
            if (trailNode[t] >= 0 || parent < 0) {
                if (curUpper > 0) {
                    if (curUpper == 1) aux1++ else aux2++
                    if (curEndsWithAux) {
                        val effectiveWordLower = if (parent < 0 && curLower % 2 == 1 && pendingInitialLetter >= 0) {
                            curLower + 1
                        } else {
                            curLower
                        }
                        if (effectiveWordLower <= 2) auxAfterSyl++ else wordFinalAux++
                        if (parent < 0 && totalWords > 1) auxBeforeNextWord++
                    } else {
                        inlineAux++
                    }
                }
                curUpper = 0
                curLower = 0
                curEndsWithAux = false
                curStarted = false
            }
            t = parent
        }
        if (totalLower % 2 == 1 && pendingInitialLetter >= 0) totalLower++
        out[0] = if (totalLower >= 2) totalLower ushr 1 else 1
        out[1] = aux1
        out[2] = aux2
        out[3] = auxAfterSyl
        out[4] = wordFinalAux
        out[5] = inlineAux
        out[6] = auxBeforeNextWord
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

    /** Bit mask of the [letters] of a result that are auxiliary letters */
    fun auxMask(result: Int): Int {
        var mask = 0
        var trail = resultTrail[result]
        while (trail >= 0) {
            mask = mask shl 1
            if (trailAuxLetters[trail].toInt() > 0) mask = mask or 1
            trail = trailParent[trail]
        }
        return mask
    }

    fun keys(result: Int): String = keysOf(resultTrail[result])

    /** Texts of the words of a result, in order */
    fun words(result: Int): List<String> {
        val words = ArrayList<String>()
        val hasAux = resultHasAux[result]
        var trail = resultTrail[result]
        words += if (hasAux) wordText(resultNode[result], trail) else model.text(resultNode[result])
        while (trail >= 0) {
            if (trailNode[trail] >= 0) {
                words += if (hasAux) wordText(trailNode[trail], trailParent[trail]) else model.text(trailNode[trail])
            }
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

    private fun wordAuxMatchCostForTrail(node: Int, wordEndTrail: Int): Float {
        var t = wordEndTrail
        var aux2 = -1
        var aux1 = -1
        var auxSecondSylLetter = -1
        var auxFirstSylLetter = -1
        var nonAuxAfterAux = 0
        var totalNonAux = 0
        var needSylLetters = 0
        while (t >= 0) {
            val aLen = trailAuxLetters[t].toInt()
            val ch = trailLetter[t].toInt()
            if (aLen == 2) {
                aux2 = ch
            } else if (aLen == 1) {
                aux1 = ch
                needSylLetters = 2
            } else {
                totalNonAux++
                if (aux1 < 0) {
                    nonAuxAfterAux++
                } else if (needSylLetters == 2) {
                    auxSecondSylLetter = ch
                    needSylLetters = 1
                } else if (needSylLetters == 1) {
                    auxFirstSylLetter = ch
                    needSylLetters = 0
                }
            }
            if (trailNode[t] >= 0) break
            t = trailParent[t]
        }
        if (aux1 < 0) return 0f
        if (t < 0 && totalNonAux % 2 == 1 && pendingInitialLetter >= 0) {
            totalNonAux++
            if (needSylLetters == 1) {
                auxFirstSylLetter = pendingInitialLetter
                needSylLetters = 0
            }
        }
        val sylIdx = (totalNonAux - nonAuxAfterAux) / 2 - 1
        if (sylIdx < 0 || auxFirstSylLetter < 0 || auxSecondSylLetter < 0) return Float.NaN
        val auxSyl = model.syllable(auxFirstSylLetter, auxSecondSylLetter)
        if (auxSyl < 0) return Float.NaN
        return model.wordAuxMatchCost(node, sylIdx, auxSyl, aux1, aux2)
    }

    private fun wordText(node: Int, wordEndTrail: Int): String {
        var t = wordEndTrail
        var aux2 = -1
        var aux1 = -1
        var auxEntry = -1
        var auxSecondSylLetter = -1
        var auxFirstSylLetter = -1
        var nonAuxAfterAux = 0
        var totalNonAux = 0
        var needSylLetters = 0
        while (t >= 0) {
            val aLen = trailAuxLetters[t].toInt()
            val ch = trailLetter[t].toInt()
            if (aLen == 2) {
                aux2 = ch
                if (auxEntry < 0) auxEntry = trailInlineAux[t]
            } else if (aLen == 1) {
                aux1 = ch
                if (auxEntry < 0) auxEntry = trailInlineAux[t]
                needSylLetters = 2
            } else {
                totalNonAux++
                if (aux1 < 0) {
                    nonAuxAfterAux++
                } else if (needSylLetters == 2) {
                    auxSecondSylLetter = ch
                    needSylLetters = 1
                } else if (needSylLetters == 1) {
                    auxFirstSylLetter = ch
                    needSylLetters = 0
                }
            }
            if (trailNode[t] >= 0) break
            t = trailParent[t]
        }
        val text = model.text(node)
        if (aux1 < 0) return text
        if (t < 0 && totalNonAux % 2 == 1 && pendingInitialLetter >= 0) {
            totalNonAux++
            if (needSylLetters == 1) {
                auxFirstSylLetter = pendingInitialLetter
                needSylLetters = 0
            }
        }
        val sylIdx = (totalNonAux - nonAuxAfterAux) / 2 - 1
        if (totalNonAux >= 4 && sylIdx >= 0 && auxFirstSylLetter >= 0 && auxSecondSylLetter >= 0) {
            val auxSyl = model.syllable(auxFirstSylLetter, auxSecondSylLetter)
            if (auxSyl >= 0) {
                model.wordAuxText(node, sylIdx, auxSyl, aux1, aux2)?.let { return it }
            }
        }
        if (auxEntry < 0) return text
        val auxChar = model.auxText(auxEntry)
        return when {
            totalNonAux <= 2 || nonAuxAfterAux == 0 -> text.dropLast(1) + auxChar
            sylIdx in text.indices -> text.substring(0, sylIdx) + auxChar + text.substring(sylIdx + 1)
            else -> text
        }
    }

    companion object {
        /** including auxiliary letters */
        const val MAX_LETTERS = 20
        const val MAX_RESULTS = 128
        private const val WORD_AUX_DELTA_SCALE = 0.75f
        /** Floating-point reassociation safety margin so pre-pruning never drops a hypothesis add() would keep */
        private const val PREPRUNE_EPS = 1e-4f
        private const val FNV_OFFSET_BASIS = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L
    }
}
