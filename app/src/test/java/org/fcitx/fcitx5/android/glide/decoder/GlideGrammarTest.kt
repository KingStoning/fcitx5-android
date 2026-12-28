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
        // one byte for ASCII (e.g. EOS '$'), two bytes for the usual CJK characters (0xe1 escape when low byte is 0)
        place(0, 0, entries.map { (text, weight) ->
            text.flatMap { ch ->
                when {
                    ch.code < 0x80 -> listOf(ch.code)
                    ch.code and 0xff == 0 -> listOf(0xe1, (ch.code ushr 8) + 0x40)
                    else -> listOf((ch.code ushr 8) + 0x40, ch.code and 0xff)
                }
            } to weight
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
    fun queryPrefersFullMatchAndLengthNormalizedNgram() {
        val grammar = GlideGrammar.open(
            grammarFile(
                "今天天气" to 18.4f,
                "天天" to 13.0f,
                "今天了" to 16.0f,
                "天了" to 11.5f
            )
        )!!
        // Full 4-gram match wins over partial 2-gram prefix match even when "天天" has higher surplus
        grammar.prepareContext("你好我们今天")
        Assert.assertEquals(18.4f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(18.4f, grammar.lastWeight, 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // Among competing full matches, higher length-normalized surplus wins ("今天了" beats "天了")
        Assert.assertEquals(16.0f, grammar.queryPrepared("了"), 1e-3f)
        Assert.assertEquals(3, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // Fallback to prefix match only when no full match exists
        Assert.assertEquals(13.0f, grammar.queryPrepared("天真"), 1e-3f)
        Assert.assertEquals(2, grammar.lastLength)
        Assert.assertFalse(grammar.lastFullMatch)

        // Words longer than 4 chars fall back to prefix matches and mark lastFullMatch = false
        Assert.assertEquals(18.4f, grammar.queryPrepared("天气很好啊"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertFalse(grammar.lastFullMatch)

        // Miss resets state
        Assert.assertEquals(0f, grammar.queryPrepared("没有"), 0f)
        Assert.assertEquals(0f, grammar.lastWeight, 0f)
        Assert.assertEquals(0, grammar.lastLength)
        Assert.assertFalse(grammar.lastFullMatch)

        // Direct query() convenience method matches prepareContext + queryPrepared
        Assert.assertEquals(18.4f, grammar.query("今天", "天气"), 1e-3f)
        Assert.assertTrue(grammar.lastFullMatch)
        Assert.assertEquals(0f, grammar.query("", "天气"), 0f)
        Assert.assertEquals(0f, grammar.query("今天", ""), 0f)
    }

    @Test
    fun fusedQueryPreparedHandlesMaxLengthSuffixesAndFallbacks() {
        val grammar = GlideGrammar.open(
            grammarFile(
                // 5-gram prefix match from 4-char context + 1st char of 2-char word
                "我们今天天" to 22.0f,
                // 5-gram full match from 3-char context + 2-char word (visited after 4-char context)
                "们今天天气" to 19.8f,
                // 4-gram full match from 2-char context + 2-char word with even higher surplus
                "今天天气" to 19.5f,
                // 5-gram full match for 1-char word with 4-char context
                "我们今天好" to 21.0f,
                // 5-gram full match for 4-char word with 1-char context
                "天一二三四" to 20.5f,
                // 4-gram prefix match for 4-char word with 2-char context
                "今天一二" to 19.0f,
                // Prefix-only fallback with competing lengths
                "我们今天开" to 21.5f,
                "天开" to 11.0f
            )
        )!!
        grammar.prepareContext("你好我们今天")

        // Prefix match found at i=0 ("我们今天天", surplus 3.95) must still lose to full matches at i=1,2;
        // between full matches "们今天天气" (surplus 1.75) and "今天天气" (surplus 4.40), "今天天气" wins.
        Assert.assertEquals(19.5f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // Single-char word with 4-char context reaches MAX_GRAM_CHARS = 5 as a full match
        Assert.assertEquals(21.0f, grammar.queryPrepared("好"), 1e-3f)
        Assert.assertEquals(5, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // 4-char whole word: earlier contexts (len 4,3,2) only see prefix matches ("今天一二"),
        // while 1-char context reaches full 5-gram "天一二三四" and must win with lastFullMatch = true
        Assert.assertEquals(20.5f, grammar.queryPrepared("一二三四"), 1e-3f)
        Assert.assertEquals(5, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // 5-char word is not whole (capped at 4 word chars): must stay prefix match (lastFullMatch = false)
        // Between "今天一二" (surplus 3.90) and "天一二三四" (surplus 2.45), "今天一二" wins as prefix
        Assert.assertEquals(19.0f, grammar.queryPrepared("一二三四五"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertFalse(grammar.lastFullMatch)

        // No full match for "开心": falls back to best prefix match ("我们今天开" beats "天开")
        Assert.assertEquals(21.5f, grammar.queryPrepared("开心"), 1e-3f)
        Assert.assertEquals(5, grammar.lastLength)
        Assert.assertFalse(grammar.lastFullMatch)

        // Single-char miss never leaks as a prefix match
        Assert.assertEquals(0f, grammar.queryPrepared("坏"), 0f)
        Assert.assertEquals(0, grammar.lastLength)
        Assert.assertFalse(grammar.lastFullMatch)
    }

    @Test
    fun endWeightQueriesEosSuffixesWithoutClobberingPreparedContext() {
        val grammar = GlideGrammar.open(
            grammarFile(
                "今天天气" to 18.4f,
                "了$" to 15.69f,
                "吗$" to 10.85f,
                "好了$" to 18.2f
            )
        )!!
        grammar.prepareContext("今天")
        Assert.assertEquals(15.69f, grammar.endWeight("了"), 1e-3f)
        Assert.assertEquals(18.2f, grammar.endWeight("好了"), 1e-3f)
        Assert.assertEquals(18.2f, grammar.endWeight("吃好了"), 1e-3f)
        Assert.assertEquals(10.85f, grammar.endWeight("吃了吗"), 1e-3f)
        Assert.assertEquals(0f, grammar.endWeight("很"), 0f)
        Assert.assertEquals(0f, grammar.endWeight(""), 0f)
        // Prepared context must remain intact after endWeight()
        Assert.assertEquals(18.4f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)
    }

    @Test
    fun exactWeightQueriesExactEntriesWithoutClobberingPreparedContext() {
        val grammar = GlideGrammar.open(
            grammarFile(
                "今天天气" to 18.4f,
                "天天" to 13.0f,
                "今天天气好" to 21.2f
            )
        )!!
        grammar.prepareContext("今天")
        Assert.assertEquals(18.4f, grammar.exactWeight("今天天气"), 1e-3f)
        Assert.assertEquals(13.0f, grammar.exactWeight("天天"), 1e-3f)
        Assert.assertEquals(21.2f, grammar.exactWeight("今天天气好"), 1e-3f)
        Assert.assertEquals(0f, grammar.exactWeight("不存在"), 0f)
        // Prefix of a stored entry without its own value returns 0
        Assert.assertEquals(0f, grammar.exactWeight("今天"), 0f)
        // Lengths outside 2..5 code points return 0
        Assert.assertEquals(0f, grammar.exactWeight(""), 0f)
        Assert.assertEquals(0f, grammar.exactWeight("今"), 0f)
        Assert.assertEquals(0f, grammar.exactWeight("今天天气很好"), 0f)
        // Prepared context must remain intact after exactWeight()
        Assert.assertEquals(18.4f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)
    }

    @Test
    fun prepareContextShortCircuitsRepeatedContextAndUpdatesOnChange() {
        val grammar = GlideGrammar.open(
            grammarFile(
                "今天天气" to 18.4f,
                "明天天气" to 16.2f,
                "今天好" to 15.0f,
                "明天好" to 14.0f,
                "了$" to 15.5f,
                "天天" to 12.0f
            )
        )!!

        grammar.prepareContext("今天")
        Assert.assertEquals(18.4f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // Repeated prepareContext with same literal and distinct equal String returns identical results
        grammar.prepareContext("今天")
        Assert.assertEquals(18.4f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        grammar.prepareContext(StringBuilder("今天").toString())
        Assert.assertEquals(15.0f, grammar.queryPrepared("好"), 1e-3f)
        Assert.assertEquals(3, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // Interleaved weight / endWeight / exactWeight calls do not corrupt cached context state
        Assert.assertEquals(16.2f, grammar.weight("明天", "天气"), 1e-3f)
        Assert.assertEquals(15.5f, grammar.endWeight("了"), 1e-3f)
        Assert.assertEquals(12.0f, grammar.exactWeight("天天"), 1e-3f)
        grammar.prepareContext("今天")
        Assert.assertEquals(18.4f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // Switching context properly refreshes cached trie nodes
        grammar.prepareContext("明天")
        Assert.assertEquals(16.2f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)
        Assert.assertEquals(14.0f, grammar.queryPrepared("好"), 1e-3f)
        Assert.assertEquals(3, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)

        // Switching to empty context clears prepared context, and switching back restores it
        grammar.prepareContext("")
        Assert.assertEquals(0f, grammar.queryPrepared("天气"), 0f)
        Assert.assertEquals(0, grammar.lastLength)
        Assert.assertFalse(grammar.lastFullMatch)

        grammar.prepareContext("")
        Assert.assertEquals(0f, grammar.queryPrepared("天气"), 0f)

        grammar.prepareContext("今天")
        Assert.assertEquals(18.4f, grammar.queryPrepared("天气"), 1e-3f)
        Assert.assertEquals(4, grammar.lastLength)
        Assert.assertTrue(grammar.lastFullMatch)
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
                Assert.assertTrue(grammar.query("今天天气𠀀很", word) >= 0f)
                Assert.assertTrue(grammar.endWeight(word) >= 0f)
                Assert.assertTrue(grammar.exactWeight(word) >= 0f)
            }
        }
    }
}
