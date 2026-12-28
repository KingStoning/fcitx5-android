/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.exp
import kotlin.math.min

/**
 * Finds the letters that were meant with a trace, from its shape and the language data in [model].
 * The optional [grammar] helps where words follow each other.
 *
 * @param profile finger habits of the user. It may be changed or exchanged between two traces
 */
class GlideDecoder internal constructor(
    private val model: GlideModel,
    private val grammar: GlideGrammar?,
    var profile: GlideProfile?,
    private val parameters: GlideParameters
) : GlideEngine {

    constructor(model: GlideModel, grammar: GlideGrammar? = null, profile: GlideProfile? = null) :
            this(model, grammar, profile, GlideParameters())

    /** What the user has typed lately, may be changed or exchanged like [profile] */
    var recentWords: GlideRecentWords? = null

    /** If the trace is made by the thumb of the hand that holds the phone. May be changed like [profile] */
    var thumb: GlideThumb? = null

    private val trace = GlideTrace()
    private val anchors = GlideAnchors(parameters)
    private val search = GlideSearch(model, parameters)
    private val matcher = GlideMatcher(parameters)
    private val thumbMatcher by lazy { GlideMatcher(GlideParameters.forThumb()) }
    private val letters = ByteArray(GlideSearch.MAX_LETTERS)
    private val costs = FloatArray(GlideSearch.MAX_RESULTS)

    private val cachedCandidate = IntArray(MAX_GRAMMAR_RESULTS)
    private val cachedWords = arrayOfNulls<List<String>>(MAX_GRAMMAR_RESULTS)
    private val cachedWordKeys = arrayOfNulls<List<String>>(MAX_GRAMMAR_RESULTS)
    private var cachedWordsCount = 0

    private val p1Word = arrayOfNulls<String>(MAX_GRAMMAR_RESULTS)
    private val p1Syl = IntArray(MAX_GRAMMAR_RESULTS)
    private val p1Score = FloatArray(MAX_GRAMMAR_RESULTS)

    private var p2Gen = 0
    private val p2EntryGen = IntArray(P2_CACHE_SIZE)
    private val p2Ctx = arrayOfNulls<String>(P2_CACHE_SIZE)
    private val p2Word = arrayOfNulls<String>(P2_CACHE_SIZE)
    private val p2Syl = IntArray(P2_CACHE_SIZE)
    private val p2Score = FloatArray(P2_CACHE_SIZE)

    override fun decode(
        path: GlidePath,
        layout: GlideLayout,
        context: GlideContext,
        maxResults: Int
    ): List<GlideResult> {
        if (maxResults <= 0 || !trace.load(path, layout, thumb, profile?.pull ?: 0f)) return emptyList()
        anchors.load(trace, profile)
        search.run(anchors, context, profile)
        // a syllable that was started before the trace is not a word that can be found there
        if (context.pendingInitial == '\u0000') recentWords?.takeIf { it.size > 0 }?.let(::addRecentWords)
        val candidates = compareWithTrace()
        if (candidates.isEmpty()) return emptyList()
        cachedWordsCount = 0
        if (grammar != null) addGrammarCosts(grammar, candidates, context.previousText)

        val ranking = candidates.sortedBy { costs[it] }
        val best = costs[ranking[0]]
        val total = ranking.sumOf { exp((best - costs[it]) / parameters.temperature).toDouble() }
        return ranking.take(maxResults).map {
            val probability = exp((best - costs[it]) / parameters.temperature) / total
            GlideResult(search.keys(it), cachedOrSearchWords(it).joinToString(""), costs[it], probability.toFloat())
        }
    }

    private fun cachedOrSearchWords(candidate: Int): List<String> {
        for (r in 0 until cachedWordsCount) {
            if (cachedCandidate[r] == candidate) return cachedWords[r]!!
        }
        return search.words(candidate)
    }

    /** Changes the costs of all results of the search */
    private fun addRecentWords(recent: GlideRecentWords) {
        for (i in 0 until search.resultCount) {
            val words = search.wordKeys(i)
            val before = search.resultLanguage[i] / parameters.languageWeight
            var cost = before
            for (word in words) {
                val hasAux = word.any { it in 'A'..'Z' }
                if (hasAux) {
                    val baseKeys = word.filter { it in 'a'..'z' }
                    val node = model.find(baseKeys)
                    val wordCost = if (node >= 0) model.wordCost(node) else 0f
                    cost += recent.costWithAux(word, baseKeys, wordCost) - wordCost
                } else {
                    val node = model.find(word)
                    val wordCost = if (node >= 0) model.wordCost(node) else 0f
                    cost += recent.cost(if (node >= 0) word else "", wordCost) - wordCost
                }
            }
            if (words.size > 1) cost = recent.jointCost(search.keys(i), cost)
            val change = (cost - before) * parameters.languageWeight
            search.resultCost[i] += change
            search.resultLanguage[i] += change
        }
    }

    /**
     * Fills [costs] for the best results of the search, reserving slots for the top auxiliary-code candidates.
     * @return their indices, all with different keys
     */
    private fun compareWithTrace(): List<Int> {
        val sorted = (0 until search.resultCount).sortedBy { search.resultCost[it] }
        val candidates = ArrayList<Int>(min(sorted.size, parameters.matchCount))
        val auxReserve = min(MIN_AUX_CANDIDATES, parameters.matchCount)
        val nonAuxLimit = parameters.matchCount - auxReserve
        val deferred = ArrayList<Int>(auxReserve)
        var auxCount = 0
        for (i in sorted) {
            val isAux = search.resultHasAux[i]
            if (isAux) {
                if (candidates.size < parameters.matchCount) {
                    candidates += i
                    auxCount++
                }
            } else if (candidates.size - auxCount < nonAuxLimit) {
                candidates += i
            } else if (deferred.size < auxReserve) {
                deferred += i
            }
            if (candidates.size >= parameters.matchCount && auxCount >= auxReserve) break
        }
        for (i in deferred) {
            if (candidates.size >= parameters.matchCount) break
            candidates += i
        }
        val matcher = if (thumb != null) thumbMatcher else matcher
        matcher.load(trace, profile)
        return candidates.filter { i ->
            val count = search.letters(i, letters)
            val shape = matcher.cost(letters, count)
            val beforeAux = if (search.resultHasAux[i]) search.lettersBeforeAux(i) else 0
            val auxMask = if (beforeAux != 0) search.auxMask(i) else 0
            costs[i] = shape + matcher.restCost(letters, count, beforeAux, auxMask) +
                    search.resultLanguage[i] * parameters.matchLanguageWeight / parameters.languageWeight
            shape < Float.MAX_VALUE
        }
    }

    private fun pureSyllableOf(wordKey: String): Int =
        if (wordKey.length == 2 && wordKey[0] in 'a'..'z' && wordKey[1] in 'a'..'z') {
            model.syllable(wordKey[0] - 'a', wordKey[1] - 'a')
        } else {
            -1
        }

    private fun addGrammarCosts(grammar: GlideGrammar, candidates: List<Int>, previousText: String) {
        val ranked = candidates.sortedBy { costs[it] }
        val grammarCount = min(ranked.size, MAX_GRAMMAR_RESULTS)
        cachedWordsCount = grammarCount
        for (rank in 0 until grammarCount) {
            val candidate = ranked[rank]
            val words = search.words(candidate)
            cachedCandidate[rank] = candidate
            cachedWords[rank] = words
            var hasSingleChar = false
            for (w in 0 until words.size) {
                if (words[w].length == 1) {
                    hasSingleChar = true
                    break
                }
            }
            cachedWordKeys[rank] = if (hasSingleChar) search.wordKeys(candidate) else null
        }

        // Pass 1: score first word of top candidates against previousText while prepared context is cached
        if (previousText.isNotEmpty() && grammarCount > 0) {
            grammar.prepareContext(previousText)
            var p1Count = 0
            for (rank in 0 until grammarCount) {
                val i = ranked[rank]
                val w0 = cachedWords[rank]!![0]
                val keys = cachedWordKeys[rank]
                val syl0 = if (keys != null && w0.length == 1) pureSyllableOf(keys[0]) else -1
                var hit = -1
                for (c in 0 until p1Count) {
                    if (p1Syl[c] == syl0 && p1Word[c] == w0) {
                        hit = c
                        break
                    }
                }
                val score = if (hit >= 0) {
                    p1Score[hit]
                } else {
                    scorePreparedWord(grammar, w0, syl0).also {
                        p1Word[p1Count] = w0
                        p1Syl[p1Count] = syl0
                        p1Score[p1Count] = it
                        p1Count++
                    }
                }
                costs[i] += score
            }
        }

        // Pass 2: score subsequent words in multi-word candidates, deduplicated across candidates
        if (p2Gen == Int.MAX_VALUE) {
            p2EntryGen.fill(0)
            p2Gen = 0
        }
        val gen = ++p2Gen
        var lastPreparedCtx: String? = null
        for (rank in 0 until grammarCount) {
            val i = ranked[rank]
            val words = cachedWords[rank]!!
            if (words.size <= 1) continue
            val keys = cachedWordKeys[rank]
            var textBefore = (previousText + words[0]).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
            for (w in 1 until words.size) {
                val word = words[w]
                if (textBefore.isNotEmpty()) {
                    val syl = if (keys != null && word.length == 1) pureSyllableOf(keys[w]) else -1
                    val rawHash = (textBefore.hashCode() * 31 + word.hashCode()) * 31 + syl
                    var slot = (rawHash xor (rawHash ushr 16)) and P2_CACHE_MASK
                    var hit = -1
                    var emptySlot = -1
                    for (probe in 0 until P2_CACHE_SIZE) {
                        if (p2EntryGen[slot] != gen) {
                            emptySlot = slot
                            break
                        }
                        if (p2Syl[slot] == syl && p2Word[slot] == word && p2Ctx[slot] == textBefore) {
                            hit = slot
                            break
                        }
                        slot = (slot + 1) and P2_CACHE_MASK
                    }
                    val score = if (hit >= 0) {
                        p2Score[hit]
                    } else {
                        if (textBefore != lastPreparedCtx) {
                            grammar.prepareContext(textBefore)
                            lastPreparedCtx = textBefore
                        }
                        scorePreparedWord(grammar, word, syl).also {
                            if (emptySlot >= 0) {
                                p2EntryGen[emptySlot] = gen
                                p2Ctx[emptySlot] = textBefore
                                p2Word[emptySlot] = word
                                p2Syl[emptySlot] = syl
                                p2Score[emptySlot] = it
                            }
                        }
                    }
                    costs[i] += score
                }
                textBefore = (textBefore + word).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
            }
        }

        // Unscored tail candidates receive missing grammar cost for each boundary (zero-alloc)
        val hasPrev = previousText.isNotEmpty()
        for (rank in grammarCount until ranked.size) {
            val i = ranked[rank]
            val boundaries = search.wordCount(i) - if (hasPrev) 0 else 1
            if (boundaries > 0) costs[i] += boundaries * parameters.grammarMissingCost
        }
    }

    private fun scorePreparedWord(grammar: GlideGrammar, word: String, pureSyl: Int): Float {
        var best = scorePrepared(grammar, word)
        if (pureSyl >= 0 && word.length == 1) {
            val homs = model.topHomophones(pureSyl)
            val homCosts = model.topHomophoneCosts(pureSyl)
            val primaryChar = word[0]
            val limit = min(homs.size, MAX_GRAMMAR_HOMOPHONES)
            for (h in 0 until limit) {
                val hc = homCosts[h]
                if (hc > MAX_GRAMMAR_HOMOPHONE_DELTA) break
                val ch = homs[h]
                if (ch == primaryChar) continue
                val w = grammar.queryPrepared(ch.toString())
                if (w <= 0f) continue
                val cand = scoreGrammarMatch(w, grammar.lastLength, grammar.lastFullMatch) +
                        hc * HOMOPHONE_GRAMMAR_WEIGHT
                if (cand < best) best = cand
            }
        }
        return best
    }

    private fun scorePrepared(grammar: GlideGrammar, word: String): Float {
        val weight = grammar.queryPrepared(word)
        return scoreGrammarMatch(weight, grammar.lastLength, grammar.lastFullMatch)
    }

    private fun scoreGrammarMatch(weight: Float, length: Int, fullMatch: Boolean): Float {
        if (weight <= 0f) return parameters.grammarMissingCost
        val neutral = when {
            length <= 2 -> parameters.grammarNeutral2
            length == 3 -> parameters.grammarNeutral3
            length == 4 -> parameters.grammarNeutral4
            else -> parameters.grammarNeutral5
        }
        val raw = (neutral - weight) * parameters.grammarSlope
        val adjusted = if (fullMatch) raw else raw * 0.5f + parameters.grammarMissingCost * 0.5f
        return min(adjusted, parameters.grammarMissingCost)
    }

    companion object {
        /** The grammar is only asked about the best results: it is a big file that may not be in memory */
        private const val MAX_GRAMMAR_RESULTS = 16
        private const val MIN_AUX_CANDIDATES = 8
        private const val P2_CACHE_SIZE = 128
        private const val P2_CACHE_MASK = P2_CACHE_SIZE - 1
        private const val MAX_GRAMMAR_HOMOPHONES = 3
        private const val MAX_GRAMMAR_HOMOPHONE_DELTA = 2.0f
        private const val HOMOPHONE_GRAMMAR_WEIGHT = 0.70f
    }
}
