/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide

import org.fcitx.fcitx5.android.input.glide.GlideGrip
import org.fcitx.fcitx5.android.input.glide.GlideObservation
import org.fcitx.fcitx5.android.input.glide.GlideObserver
import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.junit.Assert.assertEquals
import org.junit.Test

class GlideObserverTest {
    private val accepted = mutableListOf<String>()
    private val observer = GlideObserver {
        accepted += if (it.confirmed) "${it.keys}!" else it.keys
    }

    private fun glide(keys: String, signature: String) = observer.onGlide(
        GlideObservation(
            GlidePath(FloatArray(2), FloatArray(2), IntArray(2)),
            GlideLayout(FloatArray(26), FloatArray(26), 1f, 1f),
            GlideGrip(landscape = false), keys = keys, confirmed = false, probability = 1f
        ),
        signature
    )

    private fun assertAccepted(vararg keys: String) = assertEquals(keys.toList(), accepted)

    @Test
    fun commit() {
        glide("nihc", "1")
        assertAccepted()
        observer.onCommit("你好", "")
        assertAccepted("nihc")
        // only once
        observer.onCommit("，", "")
        observer.onContinue()
        assertAccepted("nihc")
    }

    @Test
    fun continued() {
        glide("nihc", "1")
        glide("uijp", "2")
        assertAccepted("nihc")
        observer.onContinue()
        assertAccepted("nihc", "uijp")
    }

    @Test
    fun undone() {
        glide("nihc", "1")
        observer.discard()
        observer.onContinue()
        observer.onCommit("你", "")
        assertAccepted()
    }

    @Test
    fun undoneAfterAnotherOne() {
        glide("nihc", "1")
        glide("uijp", "2")
        observer.discard()
        observer.onCommit("你好", "")
        assertAccepted("nihc")
    }

    @Test
    fun alternatives() {
        glide("nihc", "1")
        observer.onReplace("nihk", 0.1f, "2")
        observer.onReplace("nihj", 0.1f, "3")
        observer.onCommit("你行", "")
        assertAccepted("nihj!")
        // undone after that
        glide("nihc", "1")
        observer.onReplace("nihk", 0.1f, "2")
        observer.discard()
        observer.onCommit("我", "")
        assertAccepted("nihj!")
        // there's no trace any more
        observer.onReplace("nihk", 0.1f, "4")
        observer.onContinue()
        assertAccepted("nihj!")
    }

    @Test
    fun lettersCommitted() {
        glide("nihc", "1")
        observer.onCommit("nihc", "")
        observer.onContinue()
        assertAccepted()
    }

    @Test
    fun lateCommitOfTextBefore() {
        glide("nihc", "1")
        // it belongs to what was typed before
        observer.onCommit("我们", "1")
        assertAccepted()
        observer.discard()
        assertAccepted()
    }

    @Test
    fun auxEnabledPreservedOnReplace() {
        val received = mutableListOf<GlideObservation>()
        val obs = GlideObserver { received += it }
        obs.onGlide(
            GlideObservation(
                GlidePath(FloatArray(2), FloatArray(2), IntArray(2)),
                GlideLayout(FloatArray(26), FloatArray(26), 1f, 1f),
                GlideGrip(landscape = false),
                keys = "nihc",
                confirmed = false,
                probability = 0.8f,
                auxEnabled = false
            ),
            "1"
        )
        obs.onReplace("nihk", 0.2f, "2")
        obs.onCommit("你行", "")
        assertEquals(1, received.size)
        assertEquals("nihk", received[0].keys)
        assertEquals(true, received[0].confirmed)
        assertEquals(false, received[0].auxEnabled)
    }
}
