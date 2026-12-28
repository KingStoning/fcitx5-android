/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideGrammar
import org.fcitx.fcitx5.android.input.glide.decoder.GlideModel
import org.fcitx.fcitx5.android.input.glide.decoder.GlideNeuralReranker
import org.fcitx.fcitx5.android.input.glide.decoder.GlideParameters
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * The model takes some megabytes and survives recreation of input view, but it's only there
 * when glide typing is enabled.
 */
object GlideEngineHolder {
    /** [GlideDecoder] isn't thread safe, use it only here. So are the variables below */
    @OptIn(ExperimentalCoroutinesApi::class)
    val dispatcher = Dispatchers.Default.limitedParallelism(1)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private data class Stamp(val file: File, val modified: Long, val size: Long)

    private var model: GlideModel? = null
    private var reranker: GlideNeuralReranker? = null
    private var engine: GlideDecoder? = null
    private var grammarStamp: Stamp? = null

    /**
     * @param grammar Rime's language model, will be opened again if the file has changed
     * @return null if the model cannot be loaded
     */
    suspend fun get(context: Context, grammar: File?): GlideDecoder? = withContext(dispatcher) {
        val stamp = grammar?.let { Stamp(it, it.lastModified(), it.length()) }
        engine?.let { if (stamp == grammarStamp) return@withContext it }
        try {
            val model = model ?: context.resources.openRawResource(R.raw.glide_flypy)
                .use(GlideModel::load).also { model = it }
            val reranker = reranker ?: try {
                context.resources.openRawResource(R.raw.glide_reranker)
                    .use(GlideNeuralReranker::load).also { reranker = it }
            } catch (e: IOException) {
                Timber.w(e, "Cannot load neural reranker for glide typing, falling back to linear decoder")
                GlideNeuralReranker.NOOP.also { reranker = it }
            }
            GlideDecoder(model, grammar?.let(::openGrammar), null, GlideParameters(), reranker).also {
                engine = it
                grammarStamp = stamp
            }
        } catch (e: IOException) {
            Timber.e(e, "Cannot load model for glide typing")
            null
        }
    }

    /**
     * It's hundreds of megabytes, only map it. Does file I/O, don't call it in main thread
     * @return null if it's not a language model
     */
    fun openGrammar(file: File): GlideGrammar? = try {
        RandomAccessFile(file, "r").use {
            GlideGrammar.open(it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()))
        }
    } catch (e: IOException) {
        Timber.w(e, "Cannot open grammar model")
        null
    } catch (e: IllegalArgumentException) {
        // larger than 2GB
        Timber.w(e, "Cannot open grammar model")
        null
    }

    fun release() {
        scope.launch {
            model = null
            reranker = null
            engine = null
            grammarStamp = null
            GlideProfiles.recentWords.clear()
        }
    }
}
