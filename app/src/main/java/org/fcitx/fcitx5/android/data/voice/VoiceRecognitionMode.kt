/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

enum class VoiceRecognitionMode(override val stringRes: Int) : ManagedPreferenceEnum {
    /** "一句话识别": only returns the final text, higher accuracy */
    Sentence(R.string.voice_mode_sentence),

    /** "实时语音识别": shows text while speaking */
    Realtime(R.string.voice_mode_realtime);
}

/**
 * Value of `X-Api-Resource-Id`, only used by [VoiceRecognitionMode.Sentence]
 */
enum class VoiceSentenceModel(
    override val stringRes: Int,
    val resourceId: String
) : ManagedPreferenceEnum {
    V2(R.string.voice_model_v2, "volc.seedasr.sauc.duration"),
    V2Concurrent(R.string.voice_model_v2_concurrent, "volc.seedasr.sauc.concurrent"),
    V1(R.string.voice_model_v1, "volc.bigasr.sauc.duration"),
    V1Concurrent(R.string.voice_model_v1_concurrent, "volc.bigasr.sauc.concurrent");
}
