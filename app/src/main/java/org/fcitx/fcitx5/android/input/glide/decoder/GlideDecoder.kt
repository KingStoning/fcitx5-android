/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.exp
import kotlin.math.max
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

    override fun decode(
        path: GlidePath,
        layout: GlideLayout,
        context: GlideContext,
        maxResults: Int
    ): List<GlideResult> {
        if (maxResults <= 0 || !trace.load(path, layout, thumb, profile?.pull ?: 0f)) return emptyList()
        anchors.load(trace, profile, thumb)
        search.run(anchors, context, profile)
        // a syllable that was started before the trace is not a word that can be found there
        if (context.pendingInitial == '\u0000') recentWords?.takeIf { it.size > 0 }?.let(::addRecentWords)
        val candidates = compareWithTrace()
        if (candidates.isEmpty()) return emptyList()
        if (grammar != null) addGrammarCosts(grammar, candidates, context.previousText)

        val ranking = candidates.sortedBy { costs[it] }
        val best = costs[ranking[0]]
        val total = ranking.sumOf { exp((best - costs[it]) / parameters.temperature).toDouble() }
        return ranking.take(maxResults).map {
            val probability = exp((best - costs[it]) / parameters.temperature) / total
            GlideResult(search.keys(it), search.words(it).joinToString(""), costs[it], probability.toFloat())
        }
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
                    val baseKeys = word.takeWhile { it in 'a'..'z' }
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
            val isAux = search.lettersBeforeAux(i) != 0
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
            costs[i] = shape + matcher.restCost(letters, count, search.lettersBeforeAux(i)) +
                    search.resultLanguage[i] * parameters.matchLanguageWeight / parameters.languageWeight
            shape < Float.MAX_VALUE
        }
    }

    private fun addGrammarCosts(grammar: GlideGrammar, candidates: List<Int>, previousText: String) {
        val ranked = candidates.sortedBy { costs[it] }
        val grammarCount = min(ranked.size, MAX_GRAMMAR_RESULTS)
        val allWords = Array(grammarCount) { search.words(ranked[it]) }
        val allWordKeys = Array(grammarCount) { search.wordKeys(ranked[it]) }

        // Pass 1: score first word of top candidates against previousText while prepared context is cached
        if (previousText.isNotEmpty() && grammarCount > 0) {
            grammar.prepareContext(previousText)
            for (rank in 0 until grammarCount) {
                val i = ranked[rank]
                costs[i] += scoreWordPrepared(
                    grammar, allWords[rank][0], allWordKeys[rank][0], search.resultWordAux[i]
                )
            }
        }

        // Pass 2: score standalone single-word phrases, subsequent words in multi-word candidates, and EOS
        for (rank in 0 until grammarCount) {
            val i = ranked[rank]
            val words = allWords[rank]
            val wordKeys = allWordKeys[rank]
            val hasWordAux = search.resultWordAux[i]
            if (previousText.isEmpty() && words.size == 1) {
                val word = words[0]
                val isSyntheticWordAux = hasWordAux && word.length > 1 && wordKeys[0].any { it in 'A'..'Z' }
                if (word.length in 2..5 && !isSyntheticWordAux) {
                    val ew = grammar.exactWeight(word)
                    if (ew > 0f) {
                        costs[i] += min(scoreGrammarMatch(ew, word.codePointCount(0, word.length), true), 0f)
                    }
                }
            }
            var textBefore = (previousText + words[0]).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
            for (w in 1 until words.size) {
                if (textBefore.isNotEmpty()) {
                    grammar.prepareContext(textBefore)
                    costs[i] += scoreWordPrepared(grammar, words[w], wordKeys[w], hasWordAux)
                }
                textBefore = (textBefore + words[w]).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
            }
            val totalChars = words.sumOf { it.codePointCount(0, it.length) }
            if (totalChars >= 2) {
                val eosWeight = grammar.endWeight(words.last())
                if (eosWeight > 0f) {
                    costs[i] -= min(max(eosWeight - EOS_NEUTRAL, 0f) * EOS_SLOPE, MAX_EOS_BONUS)
                }
            }
        }

        // Unscored tail candidates receive missing grammar cost for each boundary
        for (rank in grammarCount until ranked.size) {
            val i = ranked[rank]
            val words = search.words(i)
            val wordKeys = search.wordKeys(i)
            val hasWordAux = search.resultWordAux[i]
            var textBefore = previousText
            var cost = 0f
            for (w in words.indices) {
                if (textBefore.isNotEmpty()) {
                    val isSyntheticWordAux = hasWordAux && words[w].length > 1 && wordKeys[w].any { it in 'A'..'Z' }
                    if (!isSyntheticWordAux) cost += parameters.grammarMissingCost
                }
                textBefore = (textBefore + words[w]).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
            }
            costs[i] += cost
        }
    }

    private fun scoreWordPrepared(
        grammar: GlideGrammar, word: String, wordKey: String, hasWordAux: Boolean
    ): Float {
        // Synthetic multi-syllable word+aux text (e.g. "时件") should never be penalized for missing in .gram
        if (hasWordAux && word.length > 1 && wordKey.any { it in 'A'..'Z' }) {
            return min(scorePrepared(grammar, word), 0f)
        }
        // Single-syllable word without aux: evaluate top-K homophones with prior cost weighting
        if (wordKey.length == 2 && wordKey[0] in 'a'..'z' && wordKey[1] in 'a'..'z') {
            var best = scorePrepared(grammar, word)
            val syl = model.syllable(wordKey[0] - 'a', wordKey[1] - 'a')
            if (syl >= 0) {
                val homophones = model.topHomophones(syl)
                val priorCosts = model.topHomophoneCosts(syl)
                for (h in homophones.indices) {
                    val ch = homophones[h]
                    if (word.length == 1 && word[0] == ch) continue
                    val score = priorCosts[h] * HOMOPHONE_PRIOR_WEIGHT + scorePrepared(grammar, ch.toString())
                    if (score < best) best = score
                }
            }
            return best
        }
        return scorePrepared(grammar, word)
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
        private const val MAX_GRAMMAR_RESULTS = 24
        private const val MIN_AUX_CANDIDATES = 6
        private const val HOMOPHONE_PRIOR_WEIGHT = 0.12f
        private const val EOS_NEUTRAL = 10.0f
        private const val EOS_SLOPE = 0.08f
        private const val MAX_EOS_BONUS = 0.45f
    }
}
