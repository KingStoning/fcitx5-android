/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.exp

/**
 * Finds the letters that were meant with a trace, from its shape and the language data in [model].
 * The optional [grammar] helps where words follow each other.
 *
 * @param profile finger habits of the user. It may be changed or exchanged between two traces
 */
class GlideDecoder internal constructor(
    model: GlideModel,
    private val grammar: GlideGrammar?,
    var profile: GlideProfile?,
    private val parameters: GlideParameters
) : GlideEngine {

    constructor(model: GlideModel, grammar: GlideGrammar? = null, profile: GlideProfile? = null) :
            this(model, grammar, profile, GlideParameters())

    private val trace = GlideTrace()
    private val anchors = GlideAnchors(parameters)
    private val search = GlideSearch(model, parameters)
    private val matcher = GlideMatcher(parameters)
    private val letters = ByteArray(GlideSearch.MAX_LETTERS)
    private val costs = FloatArray(GlideSearch.MAX_RESULTS)

    override fun decode(
        path: GlidePath,
        layout: GlideLayout,
        context: GlideContext,
        maxResults: Int
    ): List<GlideResult> {
        if (maxResults <= 0 || !trace.load(path, layout)) return emptyList()
        anchors.load(trace, profile)
        search.run(anchors, context)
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

    /**
     * Fills [costs] for the best results of the search
     * @return their indices, all with different keys
     */
    private fun compareWithTrace(): List<Int> {
        val candidates = LinkedHashMap<String, Int>()
        for (i in (0 until search.resultCount).sortedBy { search.resultCost[it] }) {
            val keys = search.keys(i)
            if (keys !in candidates) candidates[keys] = i
            if (candidates.size >= parameters.matchCount) break
        }
        matcher.load(trace, profile)
        return candidates.values.filter { i ->
            val shape = matcher.cost(letters, search.letters(i, letters))
            costs[i] = shape + search.resultLanguage[i] * parameters.matchLanguageWeight / parameters.languageWeight
            shape < Float.MAX_VALUE
        }
    }

    private fun addGrammarCosts(grammar: GlideGrammar, candidates: List<Int>, previousText: String) {
        candidates.sortedBy { costs[it] }.forEachIndexed { rank, i ->
            costs[i] += grammarCost(grammar.takeIf { rank < MAX_GRAMMAR_RESULTS }, previousText, search.words(i))
        }
    }

    /**
     * Cost of the words because of the text before each of them, in nats
     * @param grammar null if it should not be asked, then all combinations count as unknown
     */
    private fun grammarCost(grammar: GlideGrammar?, previousText: String, words: List<String>): Float {
        var cost = 0f
        var textBefore = previousText
        for (word in words) {
            if (textBefore.isNotEmpty()) {
                val weight = grammar?.weight(textBefore, word) ?: 0f
                cost += if (weight > 0f) {
                    (parameters.grammarNeutral - weight) * parameters.grammarSlope
                } else {
                    parameters.grammarMissingCost
                }
            }
            textBefore = (textBefore + word).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
        }
        return cost
    }

    companion object {
        /** The grammar is only asked about the best results: it is a big file that may not be in memory */
        private const val MAX_GRAMMAR_RESULTS = 16
    }
}
