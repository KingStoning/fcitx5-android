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
}
