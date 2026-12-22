/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.voice

import org.fcitx.fcitx5.android.input.voice.VoiceResultText.removeTrailingFullStop
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceResultTextTest {

    @Test
    fun removesOnlyTheLastFullStop() {
        assertEquals("你好，世界", removeTrailingFullStop("你好，世界。"))
        assertEquals("你好。再见", removeTrailingFullStop("你好。再见。"))
        assertEquals("Version 1.5 is out", removeTrailingFullStop("Version 1.5 is out. "))
        assertEquals("", removeTrailingFullStop("。"))
    }

    @Test
    fun keepsOtherText() {
        listOf("", "你好", "好吗？", "好！", "等等……", "wait...", "3.5").forEach {
            assertEquals(it, removeTrailingFullStop(it))
        }
    }
}
