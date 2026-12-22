/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.text.InputType
import org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior

/**
 * Decides what a long press on space key means. In the order of priority:
 *
 * 1. other [SpaceLongPressBehavior] was selected: voice input never interferes
 * 2. composing: space key is still used for selecting candidate, however long it was pressed
 * 3. password field, or voice input was not configured: tell user the reason
 * 4. start recording
 */
object VoiceInputPolicy {

    enum class Decision { NotEnabled, Composing, Password, NotConfigured, NoPermission, Start }

    fun decide(
        behavior: SpaceLongPressBehavior,
        composing: Boolean,
        password: Boolean,
        configured: Boolean,
        permissionGranted: Boolean
    ) = when {
        behavior != SpaceLongPressBehavior.VoiceInput -> Decision.NotEnabled
        composing -> Decision.Composing
        password -> Decision.Password
        !configured -> Decision.NotConfigured
        !permissionGranted -> Decision.NoPermission
        else -> Decision.Start
    }

    fun isPassword(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT ->
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            InputType.TYPE_CLASS_NUMBER ->
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}
