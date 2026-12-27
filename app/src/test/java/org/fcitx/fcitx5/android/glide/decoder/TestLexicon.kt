/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideModel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Builds small models in the file format of [GlideModel] */
class TestLexicon {
    private class Node {
        val children = sortedMapOf<Char, Node>()
        var word: Pair<Int, String>? = null
    }

    private class Aux(val code: String, val cost: Int, val char: Char)

    private val root = Node()
    private val syllables = sortedMapOf<String, MutableList<Aux>>()
    private val bigrams = HashMap<Pair<String, String>, Int>()
    private val pairs = HashMap<String, HashMap<String, Int>>()
    private val otherPairs = HashMap<String, Int>()
    private val ends = HashMap<String, Pair<Int, Int>>()

    fun word(keys: String, text: String, cost: Float) = apply {
        var node = root
        for (c in keys) node = node.children.getOrPut(c) { Node() }
        node.word = quantize(cost) to text
        keys.chunked(2).filter { it.length == 2 }.forEach { syllables.getOrPut(it) { ArrayList() } }
    }

    fun aux(syllable: String, code: String, char: Char, cost: Float) = apply {
        syllables.getOrPut(syllable) { ArrayList() } += Aux(code, quantize(cost), char)
    }

    fun bigram(previous: String, next: String, cost: Float) = apply {
        bigrams[previous to next] = quantize(cost)
    }

    /** Both have to be words */
    fun pair(previous: String, next: String, cost: Float) = apply {
        pairs.getOrPut(previous) { HashMap() }[next] = quantize(cost)
    }

    /** Cost after [previous] of all words without [pair] */
    fun otherPairs(previous: String, cost: Float) = apply {
        pairs.getOrPut(previous) { HashMap() }
        otherPairs[previous] = quantize(cost)
    }

    /** Cost of [word] at the end, and of anything after it */
    fun end(word: String, cost: Float, more: Float) = apply {
        pairs.getOrPut(word) { HashMap() }
        ends[word] = quantize(cost) to quantize(more)
    }

    private fun quantize(cost: Float) = (cost / COST_UNIT).roundToInt()

    fun toBytes(): ByteArray {
        val nodes = arrayListOf(root)
        val keys = arrayListOf("")
        var next = 0
        while (next < nodes.size) {
            for ((letter, child) in nodes[next].children) {
                nodes += child
                keys += keys[next] + letter
            }
            next++
        }
        val contexts = keys.filter { it in pairs }
        val nextWords = keys.filter { key -> pairs.values.any { key in it } }
        val lists = contexts.map { context -> nextWords.filter { it in pairs.getValue(context) } }
        val words = nodes.mapNotNull { it.word }
        val text = words.joinToString("") { it.second }
        val aux = syllables.values.flatMap { entries -> entries.sortedBy { it.code.padEnd(2, '~') } }
        val size = 64 + 5 * nodes.size + words.size + 2 * text.length + 2 * syllables.size +
                syllables.size * syllables.size + 2 * (syllables.size + 1) + 5 * aux.size +
                (if (contexts.isEmpty()) 0 else 11 * contexts.size + 4) + 4 * nextWords.size +
                3 * lists.sumOf { it.size }
        val out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        for (value in intArrayOf(0x31444C47, 2, nodes.size, words.size, text.length, syllables.size, aux.size)) {
            out.putInt(value)
        }
        out.putFloat(COST_UNIT)
        for (value in intArrayOf(contexts.size, nextWords.size, lists.sumOf { it.size })) out.putInt(value)
        out.position(64)
        nodes.forEach { node -> out.putInt(node.children.keys.sumOf { 1 shl (it - 'a') }) }
        nodes.forEach { out.put((it.word?.first ?: 255).toByte()) }
        words.forEach { out.put(it.second.length.toByte()) }
        text.forEach { out.putChar(it) }
        syllables.keys.forEach { out.putShort(((it[0] - 'a') * 26 + (it[1] - 'a')).toShort()) }
        for (previous in syllables.keys) {
            for (following in syllables.keys) out.put((bigrams[previous to following] ?: 0).toByte())
        }
        var start = 0
        out.putShort(0)
        syllables.values.forEach {
            start += it.size
            out.putShort(start.toShort())
        }
        aux.forEach { out.put((it.code[0] - 'a').toByte()) }
        aux.forEach { out.put(if (it.code.length > 1) (it.code[1] - 'a').toByte() else -1) }
        aux.forEach { out.put(it.cost.toByte()) }
        aux.forEach { out.putChar(it.char) }
        contexts.forEach { out.putInt(keys.indexOf(it)) }
        contexts.forEach { out.put((otherPairs[it] ?: 0).toByte()) }
        contexts.forEach { out.put((ends[it]?.first ?: 0).toByte()) }
        contexts.forEach { out.put((ends[it]?.second ?: 0).toByte()) }
        if (contexts.isNotEmpty()) (0..lists.size).forEach { i -> out.putInt(lists.take(i).sumOf { it.size }) }
        nextWords.forEach { out.putInt(keys.indexOf(it)) }
        for (list in lists) list.forEach { out.putChar(nextWords.indexOf(it).toChar()) }
        contexts.forEachIndexed { i, context ->
            lists[i].forEach { out.put(pairs.getValue(context).getValue(it).toByte()) }
        }
        return out.array()
    }

    fun build(): GlideModel = GlideModel.load(toBytes().inputStream())

    companion object {
        const val COST_UNIT = 0.08f
    }
}
