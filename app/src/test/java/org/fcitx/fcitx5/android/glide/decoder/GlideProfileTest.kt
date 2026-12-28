/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide.decoder

import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlideParameters
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.fcitx.fcitx5.android.input.glide.decoder.GlideProfile
import org.fcitx.fcitx5.android.input.glide.decoder.GlideThumb
import org.junit.Assert
import org.junit.Test
import java.util.Random
import kotlin.math.hypot
import kotlin.math.max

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
    fun adaptsToOvershoot() {
        // last key is y, not t; finger goes on for more than half a key
        val decoder = GlideDecoder(TestLexicon().word("et", "特", 6f).word("ey", "也", 6f).build())
        fun shoot(keys: String): GlidePath {
            val path = TestFinger.draw(keys)
            val from = layout.centerX[keys[keys.length - 2] - 'a']
            val length = layout.centerX[keys.last() - 'a'] - from
            val factor = 1 + 0.55f * layout.keyWidth / kotlin.math.abs(length)
            for (i in path.x.indices) path.x[i] = from + (path.x[i] - from) * factor
            return path
        }
        Assert.assertEquals("ey", decoder.decode(shoot("et"), layout)[0].keys)
        val profile = GlideProfile()
        // in both directions, so it's not an offset
        repeat(100) {
            val keys = if (it % 2 == 0) "et" else "te"
            profile.observe(shoot(keys), layout, keys, false, 0.9f)
        }
        decoder.profile = profile
        Assert.assertEquals("et", decoder.decode(shoot("et"), layout)[0].keys)
    }

    @Test
    fun thumbStartsWithWhatIsKnown() {
        val finger = GlideProfile().learn(0.35f, 60)
        val before = finger.encode()
        val thumb = finger.forThumb()
        // the same habits, but not learned again
        Assert.assertEquals(before.split(",").drop(2), thumb.encode().split(",").drop(2))
        Assert.assertEquals(0, thumb.count)
        val decoder = GlideDecoder(TestLexicon().word("er", "二", 6f).word("rt", "如", 6f).build(), profile = thumb)
        decoder.thumb = TestFinger.rightThumb
        Assert.assertEquals("er", decoder.decode(draw("er", 0.6f, Random(2)), layout)[0].keys)
        // from now on each of them learns on its own
        val random = Random(5)
        repeat(100) {
            val keys = words[it % words.size]
            thumb.observe(draw(keys, -0.35f, random), layout, keys, false, 0.9f, TestFinger.rightThumb)
        }
        Assert.assertEquals(100, thumb.count)
        Assert.assertEquals(before, finger.encode())
        Assert.assertEquals("rt", decoder.decode(draw("rt", -0.6f, Random(2)), layout)[0].keys)
    }

    @Test
    fun loadsVersion1() {
        // 3 + 3 + 26 + 26 averages and the variance
        val old = "1,50," + List(58) { "200,60000" }.joinToString(",") + ",900,50000"
        val profile = GlideProfile.decode(old)
        Assert.assertEquals(50, profile.count)
        Assert.assertEquals(profile.encode(), GlideProfile.decode(profile.encode()).encode())
        Assert.assertTrue(profile.encode().startsWith("4,50,200,"))
        Assert.assertEquals(0f, profile.auxCost, 0f)
    }

    @Test
    fun loadsVersion2() {
        // the same, start and end in the direction of movement, share of auxiliary letters
        val old = "2,50," + List(58) { "200,60000" }.joinToString(",") + ",900,50000,100,20000,-100,20000,50000,30000"
        val profile = GlideProfile.decode(old)
        Assert.assertEquals(50, profile.count)
        Assert.assertEquals(0.1f, profile.startAlong, 0f)
        Assert.assertTrue(profile.auxCost < 0f)
        Assert.assertEquals(0f, profile.pull, 0f)
        Assert.assertEquals(profile.encode(), GlideProfile.decode(profile.encode()).encode())
    }

    @Test
    fun loadsVersion3() {
        // the same, and how far a thumb falls short
        val old = "3,50," + List(58) { "200,60000" }.joinToString(",") +
                ",900,50000,100,20000,-100,20000,50000,30000,-250000,40000"
        val profile = GlideProfile.decode(old)
        Assert.assertEquals(50, profile.count)
        Assert.assertEquals(-0.25f, profile.pull, 0f)
        Assert.assertEquals(GlideProfile().moveRate, profile.moveRate, 0f)
        Assert.assertEquals(profile.encode(), GlideProfile.decode(profile.encode()).encode())
    }

    /** Whether somebody draws circles, rests, or does nothing special on keys that are hit twice */
    @Test
    fun learnsHowKeysAreRepeated() {
        fun learn(path: GlidePath) = GlideProfile().apply { repeat(30) { observe(path, layout, "buui", true, 1f) } }
        val usual = GlideProfile()
        val circles = learn(TestFinger.draw("bui", detourAt = 1, detour = TestFinger.circle(0.25f)))
        Assert.assertTrue(circles.moveRate > usual.moveRate + 0.1f)
        Assert.assertTrue(circles.restRate < usual.restRate)
        val rests = learn(TestFinger.draw("buuuui"))
        Assert.assertTrue(rests.restRate > usual.restRate + 0.1f)
        Assert.assertTrue(rests.moveRate < usual.moveRate)
        val nothing = learn(TestFinger.draw("bui"))
        Assert.assertTrue(nothing.moveRate < usual.moveRate && nothing.restRate < usual.restRate)
        // nobody loses the possibility to change that
        Assert.assertTrue(nothing.moveRate > 0.05f && circles.moveRate < 0.5f)
        Assert.assertEquals(circles.moveRate, GlideProfile.decode(circles.encode()).moveRate, 0.001f)
    }

    /** Falls short of keys, the more the further away from the thumb they are */
    private fun fallShort(path: GlidePath, thumb: GlideThumb): GlidePath {
        for (i in path.x.indices) {
            val dx = thumb.rootX - path.x[i]
            val dy = thumb.rootY - path.y[i]
            val distance = hypot(dx, dy)
            val part = 0.35f * max(distance - 0.7f * thumb.screenWidth, 0f) / distance
            path.x[i] += part * dx
            path.y[i] += part * dy
        }
        return path
    }

    @Test
    fun learnsThatAThumbFallsShortOfFarKeys() {
        val right = TestFinger.rightThumb
        // everything mirrored for the left thumb
        val width = right.screenWidth
        val left = GlideThumb(width - right.rootX, right.rootY, width)
        val mirrored = GlideLayout(
            FloatArray(26) { width - layout.centerX[it] }, layout.centerY, layout.keyWidth, layout.keyHeight
        )
        fun GlidePath.mirrored() = GlidePath(FloatArray(size) { width - x[it] }, y, t)
        val rightProfile = GlideProfile()
        val leftProfile = GlideProfile()
        // q is not among them
        val learned = listOf("we", "se", "ws", "ez", "dw", "sz", "zd", "aw", "wa")
        repeat(100) {
            val keys = learned[it % learned.size]
            val path = fallShort(TestFinger.draw(keys), right)
            rightProfile.observe(path, layout, keys, true, 0.9f, right)
            leftProfile.observe(path.mirrored(), mirrored, keys, true, 0.9f, left)
        }
        Assert.assertTrue(rightProfile.pull > 0.1f)
        Assert.assertEquals(rightProfile.pull, leftProfile.pull, 0.01f)
        // helps with a key that it has never seen
        val decoder = GlideDecoder(TestLexicon().word("qu", "去", 6f).word("wu", "五", 6f).build())
        decoder.thumb = right
        fun probability(profile: GlideProfile): Float {
            decoder.profile = profile
            return decoder.decode(fallShort(TestFinger.draw("qu"), right), layout).first { it.keys == "qu" }.probability
        }
        Assert.assertTrue(probability(rightProfile) > probability(GlideProfile()))
    }

    @Test
    fun remembersUseOfAuxiliaryLetters() {
        val profile = GlideProfile()
        Assert.assertEquals(0f, profile.auxCost, 0f)
        repeat(100) { profile.observe(draw("ni", 0f, Random(1)), TestFinger.layout, "ni", false, 1f) }
        Assert.assertTrue(profile.auxCost > 0.5f)
        repeat(30) { profile.observe(draw("nip", 0f, Random(1)), TestFinger.layout, "niP", true, 1f) }
        Assert.assertTrue(profile.auxCost < -1f)
        val text = profile.encode()
        Assert.assertEquals(profile.auxCost, GlideProfile.decode(text).auxCost, 0.01f)
    }

    @Test
    fun damagedTextGivesAnEmptyProfile() {
        val empty = GlideProfile().encode()
        val text = GlideProfile().learn(0.2f, 50).encode()
        val damaged = listOf(
            "", "1", "abc", "$text,0", text.dropLast(20), "5" + text.drop(1), "3" + text.drop(1), text.replace(',', ';'),
            text.replaceFirst(",50,", ",-1,"), text.replaceFirst(",50,", ",50,999999"),
            text.substringBeforeLast(',') + ",-5", text.replaceFirst(",50,", ",99999999999,")
        )
        for (each in damaged) Assert.assertEquals(each, empty, GlideProfile.decode(each).encode())
    }

    @Test
    fun auxDisabledDoesNotUpdateAuxRate() {
        val profile = GlideProfile()
        repeat(100) {
            profile.observe(draw("ni", 0f, Random(1)), TestFinger.layout, "ni", false, 1f, auxEnabled = false)
        }
        Assert.assertEquals(100, profile.count)
        Assert.assertEquals(0f, profile.auxCost, 0f)
    }

    @Test
    fun auxCostBoundsPreservePositivity() {
        val heavyAux = GlideProfile()
        repeat(100) { heavyAux.observe(draw("nip", 0f, Random(1)), TestFinger.layout, "niP", true, 1f) }
        Assert.assertTrue("auxCost=${heavyAux.auxCost}", heavyAux.auxCost >= -1.601f)
        Assert.assertTrue("auxCost=${heavyAux.auxCost}", heavyAux.auxCost < -1.2f)

        val neverAux = GlideProfile()
        repeat(200) { neverAux.observe(draw("ni", 0f, Random(1)), TestFinger.layout, "ni", false, 1f) }
        Assert.assertTrue("auxCost=${neverAux.auxCost}", neverAux.auxCost <= 1.101f)
        Assert.assertTrue("auxCost=${neverAux.auxCost}", neverAux.auxCost > 0.8f)
    }

    @Test
    fun thumbObserveUsesThumbMatcherAndBoundsLnScale() {
        val random = Random(11)
        val profile = GlideProfile()
        repeat(120) {
            val keys = words[it % words.size]
            val path = TestFinger.draw(keys, 0.28f, random)
            profile.observe(path, layout, keys, true, 1f, TestFinger.rightThumb)
        }
        Assert.assertTrue("count=${profile.count}", profile.count > 50)
        Assert.assertTrue("lnScale=${profile.lnScale}", profile.lnScale <= 0.2201f)
        Assert.assertTrue("lnScale=${profile.lnScale}", profile.lnScale >= -0.2201f)

        // Verify explicit MAX_LN_SCALE clamp at both extremes
        val highVariance = GlideProfile.decode("1,50," + List(58) { "0,0" }.joinToString(",") + ",4000,50000")
        Assert.assertEquals(0.22f, highVariance.lnScale, 1e-4f)
        val lowVariance = GlideProfile.decode("1,50," + List(58) { "0,0" }.joinToString(",") + ",250,50000")
        Assert.assertEquals(-0.22f, lowVariance.lnScale, 1e-4f)
    }

    @Test
    fun effectiveThumbPullBlendsColdStartWithoutAlteringEncodedPull() {
        val profile = GlideProfile()
        Assert.assertEquals(0f, profile.pull, 1e-6f)
        Assert.assertEquals(GlideParameters.DEFAULT_THUMB_PULL, profile.effectiveThumbPull, 1e-6f)

        val encoded = profile.encode()
        val decoded = GlideProfile.decode(encoded)
        Assert.assertEquals(0f, decoded.pull, 1e-6f)
        Assert.assertEquals(GlideParameters.DEFAULT_THUMB_PULL, decoded.effectiveThumbPull, 1e-6f)

        // Users whose thumb reaches far keys without shortfall converge effectiveThumbPull down toward 0
        val learned = listOf("we", "se", "ws", "ez", "dw", "sz", "zd", "aw", "wa")
        repeat(80) {
            val keys = learned[it % learned.size]
            profile.observe(TestFinger.draw(keys), layout, keys, true, 1f, TestFinger.rightThumb)
        }
        Assert.assertTrue("effective=${profile.effectiveThumbPull}", profile.effectiveThumbPull < 0.04f)
        val roundTripped = GlideProfile.decode(profile.encode())
        Assert.assertEquals(profile.pull, roundTripped.pull, 1e-4f)
        Assert.assertEquals(profile.effectiveThumbPull, roundTripped.effectiveThumbPull, 1e-4f)
    }
}
