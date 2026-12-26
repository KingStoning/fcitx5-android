/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.fcitx.fcitx5.android.input.glide.decoder.GlideProfile
import org.junit.Assert
import org.junit.Test
import java.util.Random

class GlideProfileTest {
    private val layout = TestFinger.layout
    private val words = listOf("wo", "ni", "er", "et", "nihc", "jbtm", "vidc", "keyi")

    /** A trace that is [offset] key widths too far to the right */
    private fun draw(keys: String, offset: Float, random: Random): GlidePath {
        val path = TestFinger.draw(keys, 0.1f, random)
        for (i in path.x.indices) path.x[i] += offset * layout.keyWidth
        return path
    }

    private fun GlideProfile.learn(offset: Float, traces: Int, random: Random = Random(1)) = apply {
        repeat(traces) {
            val keys = words[it % words.size]
            observe(draw(keys, offset, random), layout, keys, false, 0.9f)
        }
    }

    @Test
    fun adaptsToAnOffset() {
        val lexicon = TestLexicon().word("er", "二", 6f).word("rt", "如", 6f).build()
        val decoder = GlideDecoder(lexicon)
        // between er and rt, but a bit closer to rt
        val path = draw("er", 0.6f, Random(2))
        Assert.assertEquals("rt", decoder.decode(path, layout)[0].keys)
        val profile = GlideProfile().learn(0.35f, 60)
        Assert.assertEquals(60, profile.count)
        decoder.profile = profile
        Assert.assertEquals("er", decoder.decode(path, layout)[0].keys)
        decoder.profile = null
        Assert.assertEquals("rt", decoder.decode(path, layout)[0].keys)
    }

    @Test
    fun forgetsAnotherPerson() {
        val random = Random(3)
        val decoder = GlideDecoder(TestLexicon().word("er", "二", 6f).word("rt", "如", 6f).build())
        decoder.profile = GlideProfile().learn(0.4f, 200, random).learn(-0.1f, 200, random)
        Assert.assertEquals("er", decoder.decode(draw("er", 0f, random), layout)[0].keys)
        Assert.assertEquals("rt", decoder.decode(draw("rt", 0f, random), layout)[0].keys)
    }

    @Test
    fun ignoresDoubtfulAndImpossibleObservations() {
        val empty = GlideProfile().encode()
        val profile = GlideProfile()
        val path = TestFinger.draw("nihc")
        profile.observe(path, layout, "nihc", false, 0.2f)
        profile.observe(path, layout, "nihc", false, Float.NaN)
        profile.observe(path, layout, "", true, 1f)
        profile.observe(path, layout, "ni/hc", true, 1f)
        profile.observe(path, layout, "你好", true, 1f)
        profile.observe(path, layout, "a".repeat(100), true, 1f)
        // these keys have nothing to do with the trace
        profile.observe(path, layout, "qpzm", true, 1f)
        profile.observe(GlidePath(FloatArray(0), FloatArray(0), IntArray(0)), layout, "ni", true, 1f)
        Assert.assertEquals(0, profile.count)
        Assert.assertEquals(empty, profile.encode())
        // doubtful, but confirmed; auxiliary letters are uppercase
        profile.observe(TestFinger.draw("nirx"), layout, "niRX", true, 0.1f)
        Assert.assertEquals(1, profile.count)
    }

    @Test
    fun survivesStorage() {
        val text = GlideProfile().learn(0.2f, 50).encode()
        Assert.assertTrue(text.all { it in '0'..'9' || it == ',' || it == '-' })
        val copy = GlideProfile.decode(text)
        Assert.assertEquals(50, copy.count)
        Assert.assertEquals(text, copy.encode())
    }

    @Test
    fun damagedTextGivesAnEmptyProfile() {
        val empty = GlideProfile().encode()
        val text = GlideProfile().learn(0.2f, 50).encode()
        val damaged = listOf(
            "", "1", "abc", "$text,0", text.dropLast(20), "2" + text.drop(1), text.replace(',', ';'),
            text.replaceFirst(",50,", ",-1,"), text.replaceFirst(",50,", ",50,999999"),
            text.substringBeforeLast(',') + ",-5", text.replaceFirst(",50,", ",99999999999,")
        )
        for (each in damaged) Assert.assertEquals(each, empty, GlideProfile.decode(each).encode())
    }
}
