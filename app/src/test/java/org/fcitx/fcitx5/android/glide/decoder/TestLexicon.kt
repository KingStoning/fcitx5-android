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

    private fun quantize(cost: Float) = (cost / COST_UNIT).roundToInt()

    fun toBytes(): ByteArray {
        val nodes = arrayListOf(root)
        var next = 0
        while (next < nodes.size) nodes += nodes[next++].children.values
        val words = nodes.mapNotNull { it.word }
        val text = words.joinToString("") { it.second }
        val aux = syllables.values.flatMap { entries -> entries.sortedBy { it.code.padEnd(2, '~') } }
        val size = 64 + 5 * nodes.size + words.size + 2 * text.length + 2 * syllables.size +
                syllables.size * syllables.size + 2 * (syllables.size + 1) + 5 * aux.size
        val out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        for (value in intArrayOf(0x31444C47, 1, nodes.size, words.size, text.length, syllables.size, aux.size)) {
            out.putInt(value)
        }
        out.putFloat(COST_UNIT)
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
        return out.array()
    }

    fun build(): GlideModel = GlideModel.load(toBytes().inputStream())

    companion object {
        const val COST_UNIT = 0.08f
    }
}
