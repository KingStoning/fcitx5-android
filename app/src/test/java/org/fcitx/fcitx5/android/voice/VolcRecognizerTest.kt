/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.voice

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.fcitx.fcitx5.android.data.voice.VoiceCredentials
import org.fcitx.fcitx5.android.data.voice.VoiceException
import org.fcitx.fcitx5.android.data.voice.VolcProtocol
import org.fcitx.fcitx5.android.data.voice.VolcRealtimeProtocol
import org.fcitx.fcitx5.android.data.voice.VolcRecognizer
import org.fcitx.fcitx5.android.data.voice.VolcSentenceProtocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VolcRecognizerTest {

    private val server = MockWebServer()

    /** redirect requests to mock server */
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        assertEquals("https", url.scheme)
        assertEquals("openspeech.bytedance.com", url.host)
        chain.proceed(
            chain.request().newBuilder().url(
                url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
            ).build()
        )
    }.build()

    private val received = Collections.synchronizedList(mutableListOf<Any>())
    private val disconnected = CountDownLatch(1)

    @Before
    fun setup() = server.start()

    @After
    fun teardown() {
        runCatching { server.shutdown() }
        client.dispatcher.executorService.shutdown()
    }

    private fun serve(onOpen: (WebSocket) -> Unit = {}, onMessage: (WebSocket, Any) -> Unit = { _, _ -> }) {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = onOpen(webSocket)
            override fun onMessage(webSocket: WebSocket, text: String) {
                received += text
                onMessage(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                received += bytes
                onMessage(webSocket, bytes)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                disconnected.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                disconnected.countDown()
            }
        }))
    }

    private val partials = mutableListOf<String>()

    private suspend fun recognize(
        protocol: VolcProtocol,
        audio: Channel<ByteArray> = audioOf(3)
    ) = VolcRecognizer(client, 1000, 1000)
        .recognize(protocol, VoiceCredentials(apiKey = "key"), audio) { partials += it }

    private fun audioOf(chunks: Int) = Channel<ByteArray>(Channel.UNLIMITED).apply {
        repeat(chunks) { trySend(ByteArray(3200)) }
        close()
    }

    private fun assertFails(protocol: VolcProtocol, audio: Channel<ByteArray> = audioOf(3)) = runBlocking {
        try {
            withTimeout(5000) { recognize(protocol, audio) }
            fail("should throw")
            throw AssertionError()
        } catch (e: VoiceException) {
            e
        }
    }

    private fun sentence() = VolcSentenceProtocol("volc.seedasr.sauc.duration", false)

    private fun isLast(m: Any) = m is ByteString && m[1].toInt() and 0xff == 0x22

    @Test
    fun sentence_success() = runBlocking {
        serve { ws, m ->
            if (isLast(m)) {
                ws.send(sentenceResponse("你好", false))
                ws.send(sentenceResponse("你好，世界。", true))
            }
        }
        assertEquals("你好，世界。", recognize(sentence()))
        assertEquals(listOf("你好"), partials)
        // start + 3 audio + finish
        assertEquals(5, received.size)
        val request = server.takeRequest()
        assertEquals("/api/v3/sauc/bigmodel_nostream", request.path)
        assertEquals("key", request.getHeader("X-Api-Key"))
        assertTrue(disconnected.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun realtime_success() = runBlocking {
        val prefix = "conversation.item.input_audio_transcription"
        serve { ws, m ->
            m as String
            when {
                "session.create" in m -> {
                    assertEquals(1, received.size)
                    // no audio should be sent before session.created
                    Thread.sleep(100)
                    assertEquals(1, received.size)
                    ws.send("""{"type":"session.created"}""")
                }
                "session.close" in m -> {
                    ws.send("""{"type":"$prefix.completed","item_id":"1","transcript":"好的。"}""")
                    ws.send("""{"type":"session.closed"}""")
                }
                received.size == 2 ->
                    ws.send("""{"type":"$prefix.partial","item_id":"1","partial_transcript":"好"}""")
            }
        }
        assertEquals("好的。", recognize(VolcRealtimeProtocol()))
        assertEquals(5, received.size)
        assertEquals("好的。", partials.last())
    }

    @Test
    fun cancel_disconnects_immediately() = runBlocking {
        serve()
        val audio = Channel<ByteArray>(Channel.UNLIMITED)
        val job = launch { recognize(sentence(), audio) }
        audio.send(ByteArray(3200))
        withTimeout(3000) { while (received.size < 2) delay(10) }
        job.cancelAndJoin()
        audio.trySend(ByteArray(3200))
        assertTrue(disconnected.await(2, TimeUnit.SECONDS))
        assertEquals(2, received.size)
    }

    @Test
    fun unauthorized() {
        listOf(
            """{"error":"Invalid X-Api-Key"}""",
            """{"type":"session.failed","error":{"code":"unauthorized","message":"Invalid X-Api-Key"}}"""
        ).forEach {
            server.enqueue(MockResponse().setResponseCode(401).setBody(it))
            val e = assertFails(sentence())
            assertEquals(VoiceException.Reason.Unauthorized, e.reason)
            assertEquals("HTTP 401 Invalid X-Api-Key", e.detail)
        }
    }

    @Test
    fun server_error() {
        serve { ws, m -> if (isLast(m)) ws.send(sentenceError(55000031, "busy")) }
        val e = assertFails(sentence())
        assertEquals(VoiceException.Reason.Server, e.reason)
        assertEquals("55000031 busy", e.detail)
    }

    @Test
    fun no_speech_is_not_an_error() = runBlocking {
        serve { ws, m -> if (isLast(m)) ws.send(sentenceError(45000002, "empty audio")) }
        assertEquals("", recognize(sentence()))
    }

    @Test
    fun timeout_keeps_partial_text() {
        serve { ws, m -> if (isLast(m)) ws.send(sentenceResponse("说了一半", false)) }
        val e = assertFails(sentence())
        assertEquals(VoiceException.Reason.Timeout, e.reason)
        assertEquals("说了一半", e.partialText)
    }

    @Test
    fun timeout_waiting_for_session() {
        serve()
        assertEquals(VoiceException.Reason.Timeout, assertFails(VolcRealtimeProtocol()).reason)
        assertEquals(1, received.size)
    }

    @Test
    fun closed_by_server() {
        serve(onOpen = { it.close(1000, null) })
        assertEquals(
            VoiceException.Reason.Network,
            assertFails(sentence(), Channel(Channel.UNLIMITED)).reason
        )
    }

    @Test
    fun recording_longer_than_timeouts() = runBlocking {
        serve { ws, m -> if (isLast(m)) ws.send(sentenceResponse("好", true)) }
        val audio = Channel<ByteArray>(Channel.UNLIMITED)
        launch {
            repeat(15) {
                audio.send(ByteArray(3200))
                delay(100)
            }
            audio.close()
        }
        assertEquals("好", recognize(sentence(), audio))
    }
}
