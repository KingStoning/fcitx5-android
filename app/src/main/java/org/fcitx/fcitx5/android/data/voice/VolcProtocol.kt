/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.GzipSink
import okio.GzipSource
import okio.buffer

/**
 * WebSocket message to be sent, or received
 */
sealed class VolcFrame {
    data class Text(val text: String) : VolcFrame()
    data class Binary(val bytes: ByteString) : VolcFrame()
}

sealed class VolcEvent {
    /** server is ready to receive audio */
    data object Ready : VolcEvent()

    /** full text recognized so far */
    data class Partial(val text: String) : VolcEvent()
    data class Final(val text: String) : VolcEvent()
    data class Error(val code: String, val message: String) : VolcEvent()
}

/**
 * Stateful codec for one recognition session.
 *
 * Requests should only contain audio and the options below. Do NOT add device/user identifier,
 * surrounding text, clipboard content or user dictionary into them.
 */
sealed interface VolcProtocol {
    val url: String

    /** `true` if audio can be sent right after [start], without waiting for [VolcEvent.Ready] */
    val readyOnOpen: Boolean

    fun headers(credentials: VoiceCredentials, requestId: String): Map<String, String>
    fun start(): VolcFrame
    fun audio(pcm: ByteArray): VolcFrame
    fun finish(): VolcFrame

    /** @return `null` if the frame should be ignored */
    fun decode(frame: VolcFrame): VolcEvent?

    companion object {
        const val HOST = "openspeech.bytedance.com"
        const val SAMPLE_RATE = 16000

        /** those mean "no speech in audio", rather than failure */
        val NoSpeechCodes = setOf("45000002", "20000003", "empty_audio")
    }
}

private fun JsonObject.obj(key: String) = get(key) as? JsonObject

private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

private fun parseObject(text: String) = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (_: Exception) {
    null
}

/**
 * Error can be `{"error":"message"}` or `{"error":{"code":"code","message":"message"}}`
 */
internal fun parseVolcError(body: String): String {
    val json = parseObject(body) ?: return ""
    return json.str("error") ?: json.obj("error")?.str("message").orEmpty()
}

/**
 * "一句话识别", binary protocol
 *
 * Message: header(4) [sequence(4)] [event(4)] payloadSize(4) payload
 *
 * Error message: header(4) code(4) payloadSize(4) payload
 */
class VolcSentenceProtocol(
    private val resourceId: String,
    private val removeDisfluency: Boolean
) : VolcProtocol {

    override val url = "https://${VolcProtocol.HOST}/api/v3/sauc/bigmodel_nostream"

    override val readyOnOpen = true

    override fun headers(credentials: VoiceCredentials, requestId: String) = buildMap {
        if (credentials.hasApiKey) {
            put("X-Api-Key", credentials.apiKey)
        } else {
            put("X-Api-App-Key", credentials.appId)
            put("X-Api-Access-Key", credentials.accessToken)
        }
        put("X-Api-Resource-Id", resourceId)
        put("X-Api-Request-Id", requestId)
        put("X-Api-Connect-Id", requestId)
    }

    override fun start(): VolcFrame {
        val json = buildJsonObject {
            putJsonObject("audio") {
                put("format", "pcm")
                put("codec", "raw")
                put("rate", VolcProtocol.SAMPLE_RATE)
                put("bits", 16)
                put("channel", 1)
            }
            putJsonObject("request") {
                put("model_name", "bigmodel")
                put("enable_itn", true)
                put("enable_punc", true)
                put("enable_ddc", removeDisfluency)
            }
        }
        return encode(TYPE_FULL_REQUEST, 0, SERIALIZATION_JSON, json.toString().encodeToByteArray())
    }

    override fun audio(pcm: ByteArray) = encode(TYPE_AUDIO, 0, SERIALIZATION_NONE, pcm)

    override fun finish() = encode(TYPE_AUDIO, FLAG_LAST, SERIALIZATION_NONE, ByteArray(0))

    private fun encode(type: Int, flags: Int, serialization: Int, payload: ByteArray): VolcFrame {
        val compressed = Buffer()
        GzipSink(compressed).buffer().use { it.write(payload) }
        val message = Buffer()
            .writeByte(0x11) // version = 1, header size = 1 * 4 bytes
            .writeByte((type shl 4) or flags)
            .writeByte((serialization shl 4) or COMPRESSION_GZIP)
            .writeByte(0)
            .writeInt(compressed.size.toInt())
        message.writeAll(compressed)
        return VolcFrame.Binary(message.readByteString())
    }

    override fun decode(frame: VolcFrame): VolcEvent? {
        if (frame !is VolcFrame.Binary) return null
        return try {
            decode(frame.bytes)
        } catch (_: Exception) {
            VolcEvent.Error("invalid_response", "")
        }
    }

    private fun decode(bytes: ByteString): VolcEvent? {
        val headerSize = (bytes[0].toInt() and 0x0f) * 4
        val type = (bytes[1].toInt() ushr 4) and 0x0f
        val flags = bytes[1].toInt() and 0x0f
        val gzip = (bytes[2].toInt() and 0x0f) == COMPRESSION_GZIP
        val buffer = Buffer().write(bytes).apply { skip(headerSize.toLong()) }
        return when (type) {
            TYPE_FULL_RESPONSE -> {
                if (flags and FLAG_SEQUENCE != 0) buffer.skip(4)
                if (flags and FLAG_EVENT != 0) buffer.skip(4)
                val payload = readPayload(buffer, gzip)
                val json = parseObject(payload)
                val text = json?.obj("result")?.str("text").orEmpty()
                if (flags and FLAG_LAST != 0) VolcEvent.Final(text) else VolcEvent.Partial(text)
            }
            TYPE_ERROR -> {
                val code = buffer.readInt().toUInt().toString()
                val payload = readPayload(buffer, gzip)
                VolcEvent.Error(code, parseObject(payload)?.str("error") ?: payload)
            }
            else -> null
        }
    }

    private fun readPayload(buffer: Buffer, gzip: Boolean): String {
        val payload = buffer.readByteArray(buffer.readInt().toLong())
        // error message may not be compressed even if it claims to be
        val isGzip = gzip && payload.size > 2 &&
                payload[0] == 0x1f.toByte() && payload[1] == 0x8b.toByte()
        return if (isGzip) {
            GzipSource(Buffer().write(payload)).buffer().use { it.readUtf8() }
        } else {
            payload.decodeToString()
        }
    }

    companion object {
        private const val TYPE_FULL_REQUEST = 0x1
        private const val TYPE_AUDIO = 0x2
        private const val TYPE_FULL_RESPONSE = 0x9
        private const val TYPE_ERROR = 0xf

        private const val FLAG_SEQUENCE = 0x1
        private const val FLAG_LAST = 0x2
        private const val FLAG_EVENT = 0x4

        private const val SERIALIZATION_NONE = 0x0
        private const val SERIALIZATION_JSON = 0x1

        private const val COMPRESSION_GZIP = 0x1
    }
}

/**
 * "实时语音识别", JSON protocol.
 *
 * Uses "手动分句模式", because it's the user who decides when to stop.
 * Punctuation and inverse text normalization are enabled by default on server side.
 */
class VolcRealtimeProtocol : VolcProtocol {

    override val url = "https://${VolcProtocol.HOST}/api/v3/speech-to-text/realtime"

    override val readyOnOpen = false

    /** item_id to text, in the order of appearance */
    private val items = LinkedHashMap<String, String>()

    override fun headers(credentials: VoiceCredentials, requestId: String) =
        mapOf("X-Api-Key" to credentials.apiKey)

    override fun start() = VolcFrame.Text(buildJsonObject {
        put("type", "session.create")
        putJsonObject("session") {
            put("type", "transcription")
            putJsonObject("audio") {
                putJsonObject("input") {
                    putJsonObject("format") {
                        put("type", "pcm")
                        put("rate", VolcProtocol.SAMPLE_RATE)
                    }
                    putJsonObject("transcription") {
                        put("model", "seed-asr-realtime-2.0")
                    }
                }
            }
        }
    }.toString())

    override fun audio(pcm: ByteArray) = VolcFrame.Text(buildJsonObject {
        put("type", "input_audio_buffer.append")
        put("audio", pcm.toByteString().base64())
    }.toString())

    // remaining audio would be committed by server
    override fun finish() = VolcFrame.Text(buildJsonObject {
        put("type", "session.close")
    }.toString())

    private fun update(json: JsonObject, key: String): VolcEvent {
        json.str("item_id")?.let { items[it] = json.str(key).orEmpty() }
        return VolcEvent.Partial(items.values.joinToString(""))
    }

    override fun decode(frame: VolcFrame): VolcEvent? {
        if (frame !is VolcFrame.Text) return null
        val json = parseObject(frame.text) ?: return VolcEvent.Error("invalid_response", "")
        return when (json.str("type")) {
            "session.created" -> VolcEvent.Ready
            "conversation.item.input_audio_transcription.partial" ->
                update(json, "partial_transcript")
            "conversation.item.input_audio_transcription.completed" ->
                update(json, "transcript")
            "session.closed" -> VolcEvent.Final(items.values.joinToString(""))
            "error", "session.failed" -> json.obj("error").let {
                VolcEvent.Error(it?.str("code").orEmpty(), it?.str("message").orEmpty())
            }
            else -> null
        }
    }
}
