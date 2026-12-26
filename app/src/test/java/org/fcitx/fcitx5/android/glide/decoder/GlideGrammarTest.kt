/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideGrammar
import org.junit.Assert
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

class GlideGrammarTest {

    /** Writes a file like those of librime-octagram: a header and a double array trie */
    private fun grammarFile(vararg entries: Pair<String, Float>): ByteBuffer {
        val units = IntArray(1 shl 14)
        val used = BooleanArray(units.size)
        used[0] = true
        fun place(node: Int, label: Int, entries: List<Pair<List<Int>, Float>>) {
            // a value is stored like a child with label 0
            val children = entries.groupBy { it.first.firstOrNull() ?: 0 }
            val offset = (1 until 0x2000).first { offset ->
                children.keys.none { used[node xor offset xor it] }
            }
            children.keys.forEach { used[node xor offset xor it] = true }
            units[node] = label or (if (0 in children) 1 shl 8 else 0) or (offset shl 10)
            for ((next, below) in children) {
                val child = node xor offset xor next
                if (next == 0) {
                    units[child] = (below[0].second * 10000).toInt() or (1 shl 31)
                } else {
                    place(child, next, below.map { it.first.drop(1) to it.second })
                }
            }
        }
        // two bytes for each of the usual characters
        place(0, 0, entries.map { (text, weight) ->
            text.flatMap { listOf((it.code ushr 8) + 0x40, it.code and 0xff) } to weight
        })
        val file = ByteBuffer.allocate(44 + 4 * units.size).order(ByteOrder.LITTLE_ENDIAN)
        file.put("Rime::Grammar/1.0".toByteArray()).putInt(36, units.size).putInt(40, 4)
        units.forEachIndexed { i, unit -> file.putInt(44 + 4 * i, unit) }
        return file
    }

    @Test
    fun findsCombinations() {
        val grammar = GlideGrammar.open(grammarFile("今天天气" to 18.5f, "天天" to 9f, "我们是" to 15f))!!
        Assert.assertEquals(18.5f, grammar.weight("今天", "天气"), 1e-3f)
        // only the end of the text and the start of the word have to match
        Assert.assertEquals(18.5f, grammar.weight("你好我们今天", "天气很好"), 1e-3f)
        Assert.assertEquals(9f, grammar.weight("明天", "天"), 1e-3f)
        Assert.assertEquals(15f, grammar.weight("我们", "是"), 1e-3f)
        Assert.assertEquals(0f, grammar.weight("是", "我们"), 0f)
        Assert.assertEquals(0f, grammar.weight("我们是", "的"), 0f)
        Assert.assertEquals(0f, grammar.weight("", "天气"), 0f)
        Assert.assertEquals(0f, grammar.weight("今天", ""), 0f)
    }

    @Test
    fun acceptsBuffersWithAnyPositionAndOrder() {
        val file = grammarFile("今天天气" to 18.5f).order(ByteOrder.BIG_ENDIAN)
        file.position(100)
        Assert.assertEquals(18.5f, GlideGrammar.open(file.asReadOnlyBuffer())!!.weight("今天", "天气"), 1e-3f)
        Assert.assertEquals(100, file.position())
    }

    @Test
    fun textBeforeTheTraceDecidesBetweenEqualWords() {
        val lexicon = TestLexicon().word("er", "二", 6f).word("et", "鹅", 6f).build()
        val decoder = GlideDecoder(lexicon, GlideGrammar.open(grammarFile("一二" to 18f, "白鹅" to 18f)))
        // from e to the middle between r and t
        val layout = TestFinger.layout
        val x = layout.centerX['e' - 'a']
        val path = TestFinger.path((0..20).map {
            Triple(x + 1.5f * layout.keyWidth * it / 20, layout.centerY['e' - 'a'], 8 * it)
        })
        for ((text, keys) in listOf("一" to "er", "白" to "et")) {
            Assert.assertEquals(keys, decoder.decode(path, layout, GlideContext(previousText = text))[0].keys)
        }
    }

    @Test
    fun rejectsOtherFiles() {
        Assert.assertNull(GlideGrammar.open(ByteBuffer.allocate(0)))
        Assert.assertNull(GlideGrammar.open(ByteBuffer.allocate(1000)))
        val name = "Rime::Grammar/1.0".toByteArray()
        Assert.assertNull(GlideGrammar.open(ByteBuffer.wrap(name)))
        // a header whose trie would be outside of the file
        val header = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        header.put(name).putInt(36, 100).putInt(40, 4)
        Assert.assertNull(GlideGrammar.open(header))
        header.putInt(36, 5).putInt(40, -1000)
        Assert.assertNull(GlideGrammar.open(header))
    }

    /** Random numbers behind a valid header must not lead to errors or endless loops */
    @Test
    fun survivesCorruptData() {
        val random = Random(4)
        repeat(200) {
            val file = grammarFile("今天天气" to 18f)
            for (i in 44 until file.capacity() step 4) file.putInt(i, random.nextInt())
            val grammar = GlideGrammar.open(file)!!
            for (word in listOf("你好", "，", "a", "\ud840\udc00", "\ud840")) {
                Assert.assertTrue(grammar.weight("今天天气𠀀很", word) >= 0f)
            }
        }
    }
}
