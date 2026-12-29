/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide.decoder

import kotlin.math.abs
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
    private val parameters: GlideParameters,
    private val reranker: GlideNeuralReranker? = GlideNeuralReranker.defaultInstance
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
    private val shapeBuf = FloatArray(GlideSearch.MAX_RESULTS)
    private val restBuf = FloatArray(GlideSearch.MAX_RESULTS)
    private val gramBuf = FloatArray(GlideSearch.MAX_RESULTS)
    private val bridgeBuf = FloatArray(GlideSearch.MAX_RESULTS)

    /** Highest cost of one word after another, see [addGrammarCosts] */
    private val worstGramBuf = FloatArray(GlideSearch.MAX_RESULTS)
    private val signsBuf = FloatArray(GlideSearch.MAX_RESULTS * GlideMatcher.SIGNS)
    private val keyLenBuf = IntArray(GlideSearch.MAX_RESULTS)
    private val rerankPool = IntArray(GlideSearch.MAX_RESULTS)
    private val rerankBaseCosts = FloatArray(GlideNeuralReranker.MAX_RERANK_CANDIDATES)
    private val rerankChange = FloatArray(GlideNeuralReranker.MAX_RERANK_CANDIDATES)
    private val rerankKeyCount = IntArray(GlideNeuralReranker.MAX_RERANK_CANDIDATES)
    private val rerankKeys = FloatArray(GlideNeuralReranker.MAX_RERANK_CANDIDATES * GlideNeuralReranker.KEYS_SIZE)
    private val rerankStatsBuf = IntArray(7)
    private val featBuf = FloatArray(GlideNeuralReranker.FEATURE_DIM * GlideNeuralReranker.MAX_RERANK_CANDIDATES)
    private val rerankScratch = FloatArray(
        max(GlideNeuralReranker.FEATURE_DIM, reranker?.scratchSize ?: GlideNeuralReranker.FEATURE_DIM)
    )
    private val baseKeyBuilder = StringBuilder(GlideSearch.MAX_LETTERS)

    private val cachedCandidate = IntArray(MAX_GRAMMAR_RESULTS)
    private val cachedWords = arrayOfNulls<List<String>>(MAX_GRAMMAR_RESULTS)
    private val cachedWordKeys = arrayOfNulls<List<String>>(MAX_GRAMMAR_RESULTS)
    private var cachedWordsCount = 0

    private val p1AuxSyls = IntArray(MAX_GRAMMAR_RESULTS)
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
        val pull = if (thumb == null) 0f else profile?.effectiveThumbPull ?: GlideParameters.DEFAULT_THUMB_PULL
        if (maxResults <= 0 || !trace.load(path, layout, thumb, pull)) return emptyList()
        anchors.load(trace, profile)
        search.run(anchors, context, profile)
        // a syllable that was started before the trace is not a word that can be found there
        if (context.pendingInitial == '\u0000') recentWords?.takeIf { !it.isEmpty }?.let(::addRecentWords)
        val candidates = compareWithTrace()
        if (candidates.isEmpty()) return emptyList()
        cachedWordsCount = 0
        if (grammar != null) addGrammarCosts(grammar, candidates, context.previousText)
        if (reranker != null && reranker.isActive && model.wordCount >= MIN_RERANK_LEXICON_WORDS) {
            applyNeuralReranker(reranker, candidates, context)
        }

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
                    baseKeyBuilder.setLength(0)
                    for (idx in 0 until word.length) {
                        val ch = word[idx]
                        if (ch in 'a'..'z') baseKeyBuilder.append(ch)
                    }
                    val baseKeys = baseKeyBuilder.toString()
                    val effectiveWordCost = effectiveWordKeyCost(word, MULTI_SYL_AUX_RECENT_FLOOR, 0f)
                    cost += recent.costWithAux(word, baseKeys, effectiveWordCost) - effectiveWordCost
                } else {
                    val node = model.find(word)
                    val wordCost = if (node >= 0) model.wordCost(node) else 0f
                    cost += recent.cost(if (node >= 0) word else "", wordCost) - wordCost
                }
            }
            if (words.size > 1) cost = recent.jointCost(search.keys(i), cost)
            val change = (cost - before) * parameters.languageWeight + recent.retryCost(search.keys(i))
            search.resultCost[i] += change
            search.resultLanguage[i] += change
        }
    }

    private fun twoAuxScoreCost(syl: Int, aux1: Int, aux2: Int): Float {
        val start = model.auxFirstRangeStart(syl, aux1)
        if (start < 0) return 0f
        val end = model.auxStart[syl + 1]
        val b1 = aux1.toByte()
        val b2 = aux2.toByte()
        var best = Float.POSITIVE_INFINITY
        for (entry in start until end) {
            if (model.auxFirst[entry] != b1) break
            if (model.auxSecond[entry] == b2) {
                val c = model.auxScoreCost(entry)
                if (c < best) best = c
            }
        }
        return if (best.isFinite()) best else 0f
    }

    private fun effectiveWordKeyCost(wordKey: String, multiAuxFloor: Float, fallback: Float): Float {
        var node = 0
        var baseLen = 0
        var firstLower = -1
        var secondLower = -1
        var aux1 = -1
        var aux2 = -1
        for (idx in 0 until wordKey.length) {
            val ch = wordKey[idx]
            if (ch in 'a'..'z') {
                val c = ch - 'a'
                if (baseLen == 0) firstLower = c
                else if (baseLen == 1) secondLower = c
                baseLen++
                if (node >= 0) node = model.child(node, c)
            } else if (ch in 'A'..'Z') {
                val a = ch - 'A'
                if (aux1 < 0) aux1 = a
                else if (aux2 < 0) aux2 = a
            }
        }
        val validWord = node >= 0 && model.isWord(node)
        val baseCost = if (validWord) model.wordCost(node) else fallback
        if (aux1 < 0) return baseCost
        if (baseLen == 2) {
            val syl = model.syllable(firstLower, secondLower)
            val auxDelta = if (syl >= 0) {
                if (aux2 >= 0) twoAuxScoreCost(syl, aux1, aux2)
                else model.auxFirstCost(syl, aux1).let { if (it.isFinite()) it else 0f }
            } else 0f
            return max(baseCost, baseCost + auxDelta)
        }
        return if (validWord) max(baseCost, multiAuxFloor) else fallback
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
            val rest = matcher.restCost(letters, count, beforeAux, auxMask)
            if (shape < Float.MAX_VALUE) {
                matcher.signs(letters, count, beforeAux, auxMask, signsBuf, i * GlideMatcher.SIGNS)
            }
            worstGramBuf[i] = 0f
            keyLenBuf[i] = count
            shapeBuf[i] = shape
            restBuf[i] = rest
            gramBuf[i] = 0f
            bridgeBuf[i] = 0f
            costs[i] = shape + rest +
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
            var p1AuxSylCount = 0
            for (rank in 0 until grammarCount) {
                val words = cachedWords[rank]!!
                if (words[0].length == 1) {
                    val key0 = cachedWordKeys[rank]!![0]
                    if (key0.length >= 3 && key0[0] in 'a'..'z' && key0[1] in 'a'..'z' && key0[2] in 'A'..'Z') {
                        val s = model.syllable(key0[0] - 'a', key0[1] - 'a')
                        if (s >= 0) {
                            var seen = false
                            for (k in 0 until p1AuxSylCount) {
                                if (p1AuxSyls[k] == s) {
                                    seen = true
                                    break
                                }
                            }
                            if (!seen) p1AuxSyls[p1AuxSylCount++] = s
                        }
                    }
                }
            }
            grammar.prepareContext(previousText)
            var p1Count = 0
            for (rank in 0 until grammarCount) {
                val i = ranked[rank]
                val w0 = cachedWords[rank]!![0]
                val keys = cachedWordKeys[rank]
                var syl0 = if (keys != null && w0.length == 1) pureSyllableOf(keys[0]) else -1
                if (syl0 >= 0) {
                    for (k in 0 until p1AuxSylCount) {
                        if (p1AuxSyls[k] == syl0) {
                            syl0 = -1
                            break
                        }
                    }
                }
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
                gramBuf[i] += score
                worstGramBuf[i] = max(worstGramBuf[i], score)
                val bridge = compoundBridgeBonus(previousText, w0, syl0, rank, i)
                if (bridge > 0f) {
                    val applied = if (score >= parameters.grammarMissingCost) bridge else COMPOUND_GRAM_BLEND * bridge
                    costs[i] -= applied
                    bridgeBuf[i] = applied
                }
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
                    gramBuf[i] += score
                    worstGramBuf[i] = max(worstGramBuf[i], score)
                }
                textBefore = (textBefore + word).takeLast(2 * GlideGrammar.MAX_CHARACTERS)
            }
        }

        // Unscored tail candidates receive missing grammar cost for each boundary (zero-alloc)
        val hasPrev = previousText.isNotEmpty()
        for (rank in grammarCount until ranked.size) {
            val i = ranked[rank]
            val boundaries = search.wordCount(i) - if (hasPrev) 0 else 1
            if (boundaries > 0) {
                val pen = boundaries * parameters.grammarMissingCost
                costs[i] += pen
                gramBuf[i] += pen
                worstGramBuf[i] = parameters.grammarMissingCost
            }
        }
    }

    internal fun compoundBridgeRawSaving(prevText: String, word: String, pureSyl: Int, key0: String): Float {
        var bestCompCost = model.findCompoundCost(prevText, word)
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
                val c = model.findCompoundCost(prevText, ch.toString())
                if (!c.isNaN()) {
                    val cand = c + hc * HOMOPHONE_GRAMMAR_WEIGHT
                    if (bestCompCost.isNaN() || cand < bestCompCost) bestCompCost = cand
                }
            }
        }
        if (bestCompCost.isNaN()) return 0f
        var baseline = effectiveWordKeyCost(key0, MULTI_SYL_AUX_RECENT_FLOOR, COMPOUND_FALLBACK_WORD_COST) +
                COMPOUND_BRIDGE_OFFSET
        if (word.length == 1 && key0.length >= 3 && key0[2] in 'A'..'Z') {
            baseline += parameters.compoundAuxRelief
        }
        return max(0f, baseline - bestCompCost)
    }

    private fun compoundBridgeBonus(prevText: String, word: String, pureSyl: Int, rank: Int, candidate: Int): Float {
        val cachedKeys = cachedWordKeys[rank]
        if (cachedKeys == null && pureSyl < 0) {
            if (model.findCompoundCost(prevText, word).isNaN()) return 0f
        }
        val keys = cachedKeys ?: search.wordKeys(candidate).also { cachedWordKeys[rank] = it }
        val saving = compoundBridgeRawSaving(prevText, word, pureSyl, keys[0])
        if (saving <= 0f) return 0f
        return (saving * parameters.compoundBridgeWeight).coerceIn(0f, parameters.compoundBridgeCap)
    }

    private fun applyNeuralReranker(
        activeReranker: GlideNeuralReranker,
        candidates: List<Int>,
        context: GlideContext
    ) {
        val candCount = candidates.size
        for (k in 0 until candCount) {
            rerankPool[k] = candidates[k]
        }
        for (p in 1 until candCount) {
            val idx = rerankPool[p]
            val c = costs[idx]
            var q = p - 1
            while (q >= 0 && costs[rerankPool[q]] > c) {
                rerankPool[q + 1] = rerankPool[q]
                q--
            }
            rerankPool[q + 1] = idx
        }

        val poolSize = min(candCount, GlideNeuralReranker.MAX_RERANK_CANDIDATES)
        if (poolSize <= 0) return

        val top0 = rerankPool[0]
        val bestLinearCost = costs[top0]
        val bestShapeCost = shapeBuf[top0]
        val bestKeyLen = keyLenBuf[top0]
        var bestPureCost = Float.POSITIVE_INFINITY
        var bestAuxCost = Float.POSITIVE_INFINITY
        for (r in 0 until poolSize) {
            val idx = rerankPool[r]
            val c = costs[idx]
            rerankBaseCosts[r] = c
            if (search.resultHasAux[idx]) {
                if (c < bestAuxCost) bestAuxCost = c
            } else {
                if (c < bestPureCost) bestPureCost = c
            }
        }

        val prof = profile
        val isThumb = thumb != null
        val isAdapted = prof != null && (prof.count > 0 || abs(prof.auxCost) > 1e-4f)
        val userAuxCost = prof?.auxCost ?: 0f
        val hasPrevContext = context.previousText.isNotEmpty()
        val traceLnSpeed = trace.lnSpeed
        val langScale = parameters.matchLanguageWeight / parameters.languageWeight

        for (r in 0 until poolSize) {
            val idx = rerankPool[r]
            val keyLen = keyLenBuf[idx]
            search.analyzeResultStats(idx, keyLen, rerankStatsBuf)
            GlideNeuralReranker.computeFeatures(
                rankInPool = r,
                poolSize = poolSize,
                baseLinearCost = rerankBaseCosts[r],
                bestLinearCost = bestLinearCost,
                bestPureCost = bestPureCost,
                bestAuxCost = bestAuxCost,
                shapeCost = shapeBuf[idx],
                bestShapeCost = bestShapeCost,
                restCost = restBuf[idx],
                searchLangCost = search.resultLanguage[idx] * langScale,
                gramCost = gramBuf[idx],
                compoundBridgeApplied = bridgeBuf[idx],
                keyLen = keyLen,
                bestKeyLen = bestKeyLen,
                wordCount = search.wordCount(idx),
                charLen = rerankStatsBuf[0],
                hasAux = search.resultHasAux[idx],
                aux1Count = rerankStatsBuf[1],
                aux2Count = rerankStatsBuf[2],
                auxAfterSylCount = rerankStatsBuf[3],
                wordFinalAuxCount = rerankStatsBuf[4],
                inlineAuxCount = rerankStatsBuf[5],
                auxBeforeNextWordCount = rerankStatsBuf[6],
                isThumb = isThumb,
                isAdapted = isAdapted,
                userAuxCost = userAuxCost,
                hasPrevContext = hasPrevContext,
                traceLnSpeed = traceLnSpeed,
                out = featBuf,
                offset = r * GlideNeuralReranker.FEATURE_DIM
            )
            val more = r * GlideNeuralReranker.FEATURE_DIM + GlideNeuralReranker.BASIC_FEATURES
            signsBuf.copyInto(featBuf, more, idx * GlideMatcher.SIGNS, (idx + 1) * GlideMatcher.SIGNS)
            // the rarest word, and how rare a word is that auxiliary letters ask for
            var rarest = 0f
            var rarestAux = 0f
            for (word in search.wordKeys(idx)) {
                val cost = effectiveWordKeyCost(word, 0f, COMPOUND_FALLBACK_WORD_COST)
                rarest = max(rarest, cost)
                if (word.any { it in 'A'..'Z' }) rarestAux = max(rarestAux, cost + auxRarity(word))
            }
            featBuf[more + GlideMatcher.SIGNS] = min(rarest, 20f)
            featBuf[more + GlideMatcher.SIGNS + 1] = min(rarestAux, 20f)
            featBuf[more + GlideMatcher.SIGNS + 2] = worstGramBuf[idx].coerceIn(-5f, 5f)
        }
        if (activeReranker.readsKeys) {
            val matcher = if (thumb != null) thumbMatcher else matcher
            for (r in 0 until poolSize) {
                val idx = rerankPool[r]
                val count = search.letters(idx, letters)
                // it only knows the last letters it has compared
                matcher.cost(letters, count)
                val beforeAux = if (search.resultHasAux[idx]) search.lettersBeforeAux(idx) else 0
                val auxMask = if (beforeAux != 0) search.auxMask(idx) else 0
                rerankKeyCount[r] = matcher.keySigns(
                    letters, count, beforeAux, auxMask, rerankKeys, r * GlideNeuralReranker.KEYS_SIZE
                )
            }
        }
        activeReranker.score(featBuf, poolSize, rerankScratch, rerankChange, rerankKeys, rerankKeyCount)
        for (r in 0 until poolSize) {
            costs[rerankPool[r]] += rerankChange[r]
        }
    }

    /** How much rarer the word with the auxiliary letters of [wordKey] is than the usual one with the same letters */
    private fun auxRarity(wordKey: String): Float {
        val aux = wordKey.indexOfFirst { it in 'A'..'Z' }
        if (aux < 2 || wordKey[aux - 1] !in 'a'..'z' || wordKey[aux - 2] !in 'a'..'z') return 0f
        val node = model.find(wordKey.filter { it in 'a'..'z' })
        val syllable = model.syllable(wordKey[aux - 2] - 'a', wordKey[aux - 1] - 'a')
        if (node < 0 || syllable < 0 || wordKey.count { it in 'a'..'z' } < 4) return 0f
        val second = if (aux + 1 < wordKey.length && wordKey[aux + 1] in 'A'..'Z') wordKey[aux + 1] - 'A' else -1
        val rarity = model.wordAuxMatchCost(node, aux / 2 - 1, syllable, wordKey[aux] - 'A', second)
        return if (rarity > 0f) rarity else 0f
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
        private const val MIN_RERANK_LEXICON_WORDS = 10_000
        private const val P2_CACHE_SIZE = 128
        private const val P2_CACHE_MASK = P2_CACHE_SIZE - 1
        private const val MAX_GRAMMAR_HOMOPHONES = 3
        private const val MAX_GRAMMAR_HOMOPHONE_DELTA = 2.0f
        private const val HOMOPHONE_GRAMMAR_WEIGHT = 0.70f
        private const val MULTI_SYL_AUX_RECENT_FLOOR = 7.5f
        private const val COMPOUND_FALLBACK_WORD_COST = 7.5f
        private const val COMPOUND_BRIDGE_OFFSET = 1.8f
        private const val COMPOUND_GRAM_BLEND = 0.45f
    }
}
