/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.GzipSink
import okio.GzipSource
import okio.buffer
import org.fcitx.fcitx5.android.data.voice.VoiceCredentials
import org.fcitx.fcitx5.android.data.voice.VoiceRecognitionMode
import org.fcitx.fcitx5.android.data.voice.VoiceRecorder
import org.fcitx.fcitx5.android.data.voice.VolcEvent
import org.fcitx.fcitx5.android.data.voice.VolcFrame
import org.fcitx.fcitx5.android.data.voice.VolcRealtimeProtocol
import org.fcitx.fcitx5.android.data.voice.VolcSentenceProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

fun gzip(data: ByteArray): ByteArray = Buffer().also { b ->
    GzipSink(b).buffer().use { it.write(data) }
}.readByteArray()

fun gunzip(data: ByteArray): ByteArray =
    GzipSource(Buffer().write(data)).buffer().use { it.readByteArray() }

/** response of "一句话识别" */
fun sentenceResponse(text: String, last: Boolean, sequence: Boolean = true, compress: Boolean = true): ByteString {
    val json = """{"audio_info":{"duration":800},"result":{"additions":{"log_id":"x"},"text":"$text"}}"""
    val payload = json.encodeToByteArray().let { if (compress) gzip(it) else it }
    val flags = (if (sequence) 1 else 0) or (if (last) 2 else 0)
    return Buffer().writeByte(0x11).writeByte(0x90 or flags)
        .writeByte(if (compress) 0x11 else 0x10).writeByte(0)
        .apply { if (sequence) writeInt(if (last) -3 else 3) }
        .writeInt(payload.size).write(payload).readByteString()
}

fun sentenceError(code: Int, message: String): ByteString {
    val payload = message.encodeToByteArray()
    return Buffer().writeByte(0x11).writeByte(0xf0).writeByte(0x10).writeByte(0)
        .writeInt(code).writeInt(payload.size).write(payload).readByteString()
}

class VolcProtocolTest {

    private val sentence = VolcSentenceProtocol("volc.seedasr.sauc.duration", false)

    private fun VolcFrame.bytes() = (this as VolcFrame.Binary).bytes.toByteArray()

    private fun VolcFrame.json() = Json.parseToJsonElement((this as VolcFrame.Text).text).jsonObject

    @Test
    fun sentenceStart() {
        val bytes = sentence.start().bytes()
        assertArrayEquals(byteArrayOf(0x11, 0x10, 0x11, 0x00), bytes.copyOf(4))
        val size = Buffer().write(bytes, 4, 4).readInt()
        assertEquals(bytes.size - 8, size)
        val json = Json.parseToJsonElement(
            gunzip(bytes.copyOfRange(8, bytes.size)).decodeToString()
        ).jsonObject
        // exactly what leaves the device, nothing about user or device
        assertEquals(
            """{"audio":{"format":"pcm","codec":"raw","rate":16000,"bits":16,"channel":1},""" +
                    """"request":{"model_name":"bigmodel","enable_itn":true,"enable_punc":true,"enable_ddc":false}}""",
            json.toString()
        )
    }

    @Test
    fun sentenceAudio() {
        val pcm = ByteArray(3200) { it.toByte() }
        val bytes = sentence.audio(pcm).bytes()
        assertArrayEquals(byteArrayOf(0x11, 0x20, 0x01, 0x00), bytes.copyOf(4))
        assertArrayEquals(pcm, gunzip(bytes.copyOfRange(8, bytes.size)))
        val last = sentence.finish().bytes()
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x01, 0x00), last.copyOf(4))
        assertEquals(0, gunzip(last.copyOfRange(8, last.size)).size)
    }

    @Test
    fun sentenceResponses() {
        for (sequence in listOf(true, false)) for (compress in listOf(true, false)) {
            assertEquals(
                VolcEvent.Final("你好。"),
                sentence.decode(VolcFrame.Binary(sentenceResponse("你好。", true, sequence, compress)))
            )
            assertEquals(
                VolcEvent.Partial("你"),
                sentence.decode(VolcFrame.Binary(sentenceResponse("你", false, sequence, compress)))
            )
        }
        assertEquals(
            VolcEvent.Error("45000001", "bad request"),
            sentence.decode(VolcFrame.Binary(sentenceError(45000001, """{"error":"bad request"}""")))
        )
    }

    @Test
    fun sentenceMalformedResponse() {
        val full = sentenceResponse("你好", true)
        for (size in 0 until full.size) {
            val event = sentence.decode(VolcFrame.Binary(full.substring(0, size)))
            assertTrue("size=$size $event", event is VolcEvent.Error)
        }
    }

    @Test
    fun sentenceHeaders() {
        val new = sentence.headers(VoiceCredentials(apiKey = "k", appId = "a", accessToken = "t"), "id")
        assertEquals("k", new["X-Api-Key"])
        assertFalse("X-Api-App-Key" in new)
        assertEquals("volc.seedasr.sauc.duration", new["X-Api-Resource-Id"])
        assertEquals("id", new["X-Api-Request-Id"])
        val legacy = sentence.headers(VoiceCredentials(appId = "a", accessToken = "t"), "id")
        assertEquals("a", legacy["X-Api-App-Key"])
        assertEquals("t", legacy["X-Api-Access-Key"])
        assertFalse("X-Api-Key" in legacy)
    }

    @Test
    fun realtimeRequests() {
        val p = VolcRealtimeProtocol()
        assertEquals(
            """{"type":"session.create","session":{"type":"transcription","audio":{"input":{""" +
                    """"format":{"type":"pcm","rate":16000},"transcription":{"model":"seed-asr-realtime-2.0"}}}}}""",
            p.start().json().toString()
        )
        assertEquals(
            """{"type":"input_audio_buffer.append","audio":"${byteArrayOf(1, 2, 3, 4).toByteString().base64()}"}""",
            p.audio(byteArrayOf(1, 2, 3, 4)).json().toString()
        )
        assertEquals("""{"type":"session.close"}""", p.finish().json().toString())
    }

    @Test
    fun realtimeMultipleItems() {
        val p = VolcRealtimeProtocol()
        fun decode(s: String) = p.decode(VolcFrame.Text(s))
        val prefix = "conversation.item.input_audio_transcription"
        assertEquals(VolcEvent.Ready, decode("""{"type":"session.created","session":{"id":"s"}}"""))
        assertEquals(
            VolcEvent.Partial("今天"),
            decode("""{"type":"$prefix.partial","item_id":"1","partial_transcript":"今天"}""")
        )
        assertNull(decode("""{"type":"input_audio_buffer.committed","item_id":"1","previous_item_id":null}"""))
        assertEquals(
            VolcEvent.Partial("今天明天"),
            decode("""{"type":"$prefix.partial","item_id":"2","partial_transcript":"明天"}""")
        )
        // the first item is finalized after the second one appears
        assertEquals(
            VolcEvent.Partial("今天，明天"),
            decode("""{"type":"$prefix.completed","item_id":"1","transcript":"今天，"}""")
        )
        decode("""{"type":"$prefix.completed","item_id":"2","transcript":"明天。"}""")
        assertEquals(VolcEvent.Final("今天，明天。"), decode("""{"type":"session.closed"}"""))
        assertEquals(
            VolcEvent.Error("invalid_value", "m"),
            decode("""{"type":"session.failed","error":{"type":"x","code":"invalid_value","message":"m","param":null}}""")
        )
        assertTrue(decode("not json") is VolcEvent.Error)
    }

    @Test
    fun credentials() {
        val legacy = VoiceCredentials(appId = "a", accessToken = "t")
        assertTrue(legacy.isUsableFor(VoiceRecognitionMode.Sentence))
        assertFalse(legacy.isUsableFor(VoiceRecognitionMode.Realtime))
        assertFalse(VoiceCredentials(appId = "a").isUsableFor(VoiceRecognitionMode.Sentence))
        assertFalse(VoiceCredentials(apiKey = "secret").toString().contains("secret"))
        assertTrue(VoiceCredentials.isValidValue("abc-DEF_123=="))
        listOf("a b", "a\nb", "中").forEach { assertFalse(VoiceCredentials.isValidValue(it)) }
    }

    @Test
    fun level() {
        assertEquals(0f, VoiceRecorder.level(ByteArray(3200)))
        val loud = ByteArray(3200) { if (it % 2 == 0) 0xff.toByte() else 0x7f }
        assertEquals(1f, VoiceRecorder.level(loud))
    }
}
