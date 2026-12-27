/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

object VoiceResultText {

    /**
     * Recognizer always ends the result with a full stop, which is unwanted in most cases.
     * Other punctuations (including question/exclamation mark and ellipsis) are kept.
     */
    fun removeTrailingFullStop(text: String): String {
        val trimmed = text.trimEnd()
        return when {
            trimmed.endsWith('。') -> trimmed.trimEnd('。')
            trimmed.endsWith('.') && !trimmed.endsWith("..") -> trimmed.dropLast(1)
            else -> text
        }
    }
}
