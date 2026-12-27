/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 16 kHz mono PCM recorder. Audio only exists in memory, and is never written to storage.
 */
class VoiceRecorder {

    @Volatile
    private var stopped = false

    fun stop() {
        stopped = true
    }

    /**
     * Send audio to [output] until [stop] was called or [MAX_DURATION_MS] reached, then close it.
     *
     * @param onLevel volume in range 0f..1f, called on background thread
     * @return duration of recorded audio in ms
     */
    @SuppressLint("MissingPermission") // checked by caller
    suspend fun record(
        output: SendChannel<ByteArray>,
        onLevel: (Float) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val record = try {
            val minSize = AudioRecord.getMinBufferSize(
                VolcProtocol.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                VolcProtocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minSize, CHUNK_BYTES * 4)
            )
        } catch (_: Exception) {
            throw VoiceException(VoiceException.Reason.Microphone)
        }
        var duration = 0
        try {
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                throw VoiceException(VoiceException.Reason.Microphone)
            }
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw VoiceException(VoiceException.Reason.Microphone)
            }
            while (!stopped && duration < MAX_DURATION_MS) {
                ensureActive()
                val chunk = ByteArray(CHUNK_BYTES)
                var size = 0
                while (size < chunk.size) {
                    val n = record.read(chunk, size, chunk.size - size)
                    if (n <= 0) throw VoiceException(VoiceException.Reason.Microphone)
                    size += n
                }
                duration += CHUNK_MS
                output.send(chunk)
                onLevel(level(chunk))
            }
            duration
        } finally {
            record.release()
            output.close()
        }
    }

    companion object {
        const val CHUNK_MS = 100
        const val MAX_DURATION_MS = 120_000
        private const val CHUNK_BYTES = VolcProtocol.SAMPLE_RATE * 2 * CHUNK_MS / 1000

        /** map -60dBFS..-10dBFS to 0f..1f */
        fun level(pcm: ByteArray): Float {
            var sum = 0.0
            for (i in 0 until pcm.size - 1 step 2) {
                val sample = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)
                sum += sample.toDouble() * sample
            }
            val rms = sqrt(sum / maxOf(pcm.size / 2, 1)) / Short.MAX_VALUE
            if (rms <= 0.0) return 0f
            return ((20 * log10(rms) + 60) / 50).coerceIn(0.0, 1.0).toFloat()
        }
    }
}
