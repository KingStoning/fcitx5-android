/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.voice

import android.text.InputType
import org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior
import org.fcitx.fcitx5.android.input.voice.VoiceInputPolicy
import org.fcitx.fcitx5.android.input.voice.VoiceInputPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceInputPolicyTest {

    private fun decide(
        behavior: SpaceLongPressBehavior = SpaceLongPressBehavior.VoiceInput,
        composing: Boolean = false,
        password: Boolean = false,
        configured: Boolean = true,
        permissionGranted: Boolean = true
    ) = VoiceInputPolicy.decide(behavior, composing, password, configured, permissionGranted)

    @Test
    fun startsOnlyWhenIdle() {
        assertEquals(Decision.Start, decide())
        assertEquals(Decision.Composing, decide(composing = true))
    }

    @Test
    fun neverInterferesWithOtherBehaviors() {
        SpaceLongPressBehavior.entries.filter { it != SpaceLongPressBehavior.VoiceInput }.forEach {
            assertEquals(Decision.NotEnabled, decide(it))
            assertEquals(Decision.NotEnabled, decide(it, composing = true, password = true))
        }
    }

    @Test
    fun composingTakesPrecedenceOverPrompts() {
        assertEquals(
            Decision.Composing,
            decide(composing = true, password = true, configured = false, permissionGranted = false)
        )
    }

    @Test
    fun requirements() {
        assertEquals(Decision.Password, decide(password = true))
        assertEquals(Decision.NotConfigured, decide(configured = false))
        assertEquals(Decision.NoPermission, decide(permissionGranted = false))
    }

    @Test
    fun passwordFields() {
        val text = InputType.TYPE_CLASS_TEXT
        listOf(
            text or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            text or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ).forEach { assertTrue(VoiceInputPolicy.isPassword(it)) }
        listOf(
            text,
            text or InputType.TYPE_TEXT_VARIATION_URI,
            text or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_NULL
        ).forEach { assertFalse(VoiceInputPolicy.isPassword(it)) }
    }
}
