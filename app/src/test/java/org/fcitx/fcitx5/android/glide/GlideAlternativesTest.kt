/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide

import org.fcitx.fcitx5.android.input.glide.GlideAlternatives
import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult
import org.junit.Assert
import org.junit.Test

class GlideAlternativesTest {
    private fun choose(vararg results: Triple<String, String, Float>) =
        GlideAlternatives.choose(results.map { (keys, text, p) -> GlideResult(keys, text, 0f, p) }, 3).map { it.keys }

    @Test
    fun likelyOnesWithDifferentTexts() {
        Assert.assertEquals(emptyList<String>(), choose())
        Assert.assertEquals(emptyList<String>(), choose(Triple("ni", "你", 1f)))
        Assert.assertEquals(
            listOf("mi"),
            choose(Triple("ni", "你", 0.6f), Triple("na", "你", 0.2f), Triple("mi", "米", 0.1f), Triple("bi", "比", 0.008f))
        )
        Assert.assertEquals(
            listOf("b", "c", "d"),
            choose(
                Triple("a", "a", 0.5f), Triple("b", "b", 0.2f), Triple("c", "c", 0.1f), Triple("d", "d", 0.1f),
                Triple("e", "e", 0.05f)
            )
        )
    }

    @Test
    fun sameTextAuxIsPreserved() {
        Assert.assertEquals(
            listOf("niR", "mi"),
            choose(
                Triple("ni", "你", 0.6f), Triple("niR", "你", 0.2f), Triple("niRX", "你", 0.1f),
                Triple("mi", "米", 0.1f)
            )
        )
        // low-probability same-text aux still gets a place via aux threshold
        Assert.assertEquals(
            listOf("mi", "uiO"),
            choose(Triple("ui", "是", 0.8f), Triple("mi", "米", 0.1f), Triple("uiO", "是", 0.005f))
        )
        // unless the best result already has auxiliary letters
        Assert.assertEquals(
            listOf("mi"),
            choose(
                Triple("niR", "你", 0.6f), Triple("niRX", "你", 0.2f), Triple("ni", "你", 0.1f),
                Triple("mi", "米", 0.05f)
            )
        )
    }

    @Test
    fun auxiliaryLettersGetAPlace() {
        val aux = Triple("niR", "妳", 0.02f)
        Assert.assertEquals(listOf("niR"), choose(Triple("nir", "a", 0.9f), aux))
        Assert.assertEquals(
            listOf("b", "c", "niR"),
            choose(Triple("a", "a", 0.5f), Triple("b", "b", 0.2f), Triple("c", "c", 0.1f), Triple("d", "d", 0.05f), aux)
        )
        // not instead of a much better one
        Assert.assertEquals(
            listOf("b", "c", "d"),
            choose(
                Triple("a", "a", 0.4f), Triple("b", "b", 0.2f), Triple("c", "c", 0.2f), Triple("d", "d", 0.15f),
                Triple("niR", "妳", 0.005f)
            )
        )
        Assert.assertEquals(
            listOf("b", "c", "d"),
            choose(
                Triple("miR", "a", 0.6f), Triple("b", "b", 0.2f), Triple("c", "c", 0.1f), Triple("d", "d", 0.05f), aux
            )
        )
        Assert.assertEquals(listOf("niR"), choose(Triple("nir", "a", 0.9f), Triple("niR", "妳", 0.005f)))
        Assert.assertEquals(emptyList<String>(), choose(Triple("nir", "a", 0.9f), Triple("niR", "妳", 0.001f)))
    }

    @Test
    fun neverEmitsDuplicateTextChips() {
        // Pure-key and inline-aux readings that resolve to the same display text ("今天学习")
        // must never produce two identical chips side-by-side.
        val chosen1 = GlideAlternatives.choose(
            listOf(
                GlideResult("jbtmxxwu", "今天下午", 0f, 0.50f),
                GlideResult("jbtmxtxi", "今天学习", 0f, 0.22f),
                GlideResult("jbtmxtXxi", "今天学习", 0f, 0.12f),
                GlideResult("jbtmxxxi", "今天消息", 0f, 0.06f)
            ),
            3
        )
        Assert.assertEquals(listOf("jbtmxtxi", "jbtmxxxi"), chosen1.map { it.keys })
        Assert.assertEquals(chosen1.size, chosen1.map { it.text }.distinct().size)

        // Reverse order (aux reading ranked ahead of pure reading with identical text)
        val chosen2 = GlideAlternatives.choose(
            listOf(
                GlideResult("jbtmxxwu", "今天下午", 0f, 0.50f),
                GlideResult("jbtmxtXxi", "今天学习", 0f, 0.22f),
                GlideResult("jbtmxtxi", "今天学习", 0f, 0.12f),
                GlideResult("jbtmxxxi", "今天消息", 0f, 0.06f)
            ),
            3
        )
        Assert.assertEquals(listOf("jbtmxtXxi", "jbtmxxxi"), chosen2.map { it.keys })
        Assert.assertEquals(chosen2.size, chosen2.map { it.text }.distinct().size)
    }

    @Test
    fun sameTextAuxNeverSuppressesDistinctAuxHomophone() {
        // Full bar: same-text aux `viUdc` ("知道") must yield to distinct-text aux `viFdc` ("指导")
        Assert.assertEquals(
            listOf("vudc", "gidc", "viFdc"),
            choose(
                Triple("vidc", "知道", 0.60f),
                Triple("viUdc", "知道", 0.15f),
                Triple("vudc", "主刀", 0.08f),
                Triple("gidc", "轨道", 0.05f),
                Triple("viFdc", "指导", 0.008f)
            )
        )
        // Non-full bar: distinct-text aux `viFdc` ("指导") is still appended even when `viUdc` is present
        Assert.assertEquals(
            listOf("viUdc", "vudc", "viFdc"),
            choose(
                Triple("vidc", "知道", 0.75f),
                Triple("viUdc", "知道", 0.15f),
                Triple("vudc", "主刀", 0.08f),
                Triple("viFdc", "指导", 0.008f)
            )
        )
        // Both below MIN_PROBABILITY: distinct-text `viFdc` ("指导") is preferred over same-text `viUdc` ("知道")
        Assert.assertEquals(
            listOf("vudc", "viFdc"),
            choose(
                Triple("vidc", "知道", 0.80f),
                Triple("vudc", "主刀", 0.10f),
                Triple("viUdc", "知道", 0.009f),
                Triple("viFdc", "指导", 0.008f)
            )
        )
    }
}
