/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.voice

import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * @param detail error code and message from server. MUST NOT contain credentials
 * @param partialText text recognized before the error
 */
class VoiceException(
    val reason: Reason,
    val detail: String = "",
    val partialText: String = ""
) : Exception("$reason $detail") {
    enum class Reason { Microphone, Network, Timeout, Unauthorized, Server }
}

/**
 * This is the ONLY place in this app that accesses network
 */
class VolcRecognizer(
    private val client: OkHttpClient = defaultClient,
    private val readyTimeout: Long = 10_000L,
    private val resultTimeout: Long = 15_000L
) {

    private sealed class Signal {
        data object Open : Signal()
        data class Message(val frame: VolcFrame) : Signal()
        data object Closed : Signal()
        data class Failure(val httpCode: Int?, val message: String) : Signal()
        data object Timeout : Signal()
    }

    private fun WebSocket.send(frame: VolcFrame) = when (frame) {
        is VolcFrame.Text -> send(frame.text)
        is VolcFrame.Binary -> send(frame.bytes)
    }

    /**
     * Send [audio] until it was closed, then wait for final result.
     * Connection would be dropped immediately when cancelled.
     */
    suspend fun recognize(
        protocol: VolcProtocol,
        credentials: VoiceCredentials,
        audio: ReceiveChannel<ByteArray>,
        onPartial: (String) -> Unit
    ): String = coroutineScope {
        val signals = Channel<Signal>(Channel.UNLIMITED)
        val request = Request.Builder().url(protocol.url).apply {
            protocol.headers(credentials, UUID.randomUUID().toString()).forEach { (k, v) ->
                header(k, v)
            }
        }.build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                signals.trySend(Signal.Open)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                signals.trySend(Signal.Message(VolcFrame.Text(text)))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                signals.trySend(Signal.Message(VolcFrame.Binary(bytes)))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                signals.trySend(Signal.Closed)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // only available when handshake failed
                val message = try {
                    response?.peekBody(MAX_ERROR_BODY_SIZE)?.string()?.let(::parseVolcError)
                } catch (_: Exception) {
                    null
                }
                signals.trySend(Signal.Failure(response?.code, message.orEmpty()))
            }
        })
        var timeoutJob = launch {
            delay(readyTimeout)
            signals.send(Signal.Timeout)
        }
        var text = ""
        fun fail(reason: VoiceException.Reason, detail: String = ""): Nothing =
            throw VoiceException(reason, detail, text)

        fun startSending() = launch {
            for (pcm in audio) {
                ws.send(protocol.audio(pcm))
            }
            ws.send(protocol.finish())
            timeoutJob = this@coroutineScope.launch {
                delay(resultTimeout)
                signals.send(Signal.Timeout)
            }
        }

        fun onReady() {
            timeoutJob.cancel()
            startSending()
        }

        var graceful = false
        try {
            for (signal in signals) when (signal) {
                is Signal.Open -> {
                    ws.send(protocol.start())
                    if (protocol.readyOnOpen) onReady()
                }
                is Signal.Message -> when (val event = protocol.decode(signal.frame)) {
                    null -> {}
                    is VolcEvent.Ready -> onReady()
                    is VolcEvent.Partial -> if (event.text.isNotEmpty()) {
                        text = event.text
                        onPartial(text)
                    }
                    is VolcEvent.Final -> {
                        graceful = true
                        return@coroutineScope event.text
                    }
                    is VolcEvent.Error -> {
                        if (event.code in VolcProtocol.NoSpeechCodes) return@coroutineScope text
                        fail(
                            VoiceException.Reason.Server,
                            "${event.code} ${event.message}".trim().take(MAX_DETAIL_LENGTH)
                        )
                    }
                }
                is Signal.Closed -> fail(VoiceException.Reason.Network)
                is Signal.Failure -> {
                    val detail =
                        "HTTP ${signal.httpCode} ${signal.message}".trim().take(MAX_DETAIL_LENGTH)
                    when (signal.httpCode) {
                        // connection was lost after a successful handshake
                        null, 101 -> fail(VoiceException.Reason.Network)
                        401, 403 -> fail(VoiceException.Reason.Unauthorized, detail)
                        else -> fail(VoiceException.Reason.Server, detail)
                    }
                }
                is Signal.Timeout -> fail(VoiceException.Reason.Timeout)
            }
            fail(VoiceException.Reason.Network)
        } finally {
            coroutineContext.cancelChildren()
            if (graceful) ws.close(1000, null) else ws.cancel()
        }
    }

    companion object {
        private const val MAX_DETAIL_LENGTH = 200
        private const val MAX_ERROR_BODY_SIZE = 4096L

        /**
         * - TLS only
         * - never follow redirects, otherwise credentials may be sent to other hosts
         * - no cookie, no cache, no logging
         */
        private val defaultClient by lazy {
            OkHttpClient.Builder()
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(8, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val url = chain.request().url
                    check(url.isHttps && url.host == VolcProtocol.HOST)
                    chain.proceed(chain.request())
                }
                .build()
        }
    }
}
