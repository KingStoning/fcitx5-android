/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult
import java.util.UUID
import kotlin.math.roundToInt

/**
 * One glide and what became of it, a line of JSON in the exported file. Only made if the user wants it,
 * see [GlideRecordStore].
 *
 * @param id tells records apart when they are imported again
 * @param x,y points of the trace in pixels, relative to the keyboard, and [t] their time in ms
 * @param keyX,keyY centers of the letter keys, a to z
 * @param thumb x and y of the root of the thumb and the width of the screen, null for other fingers
 * @param before text before the glide, as far as the decoder has seen it
 * @param results what the decoder has found, the best one first
 * @param entered keys that were passed to Rime, null if it did not accept any
 * @param offered indices in [results] of the other readings to choose from
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class GlideRecord(
    val id: String,
    val version: String,
    val time: Long,
    val x: List<Int>,
    val y: List<Int>,
    val t: List<Int>,
    val keyWidth: Int,
    val keyHeight: Int,
    val keyX: List<Int>,
    val keyY: List<Int>,
    val landscape: Boolean = false,
    val oneHanded: Boolean = false,
    val leftHand: Boolean = false,
    val thumb: List<Int>? = null,
    val aux: String,
    val before: String = "",
    val previousSyllable: String = "",
    val pendingInitial: String = "",
    val results: List<Result> = emptyList(),
    @EncodeDefault val entered: String? = null,
    val offered: List<Int> = emptyList(),
    /** How many of [offered] there was space for. 0 if user went on before they were there */
    @EncodeDefault val visible: Int = 0,
    /** Keys of those that were tapped, in this order. Empty if user has not picked any */
    @EncodeDefault val picked: List<String> = emptyList(),
    @EncodeDefault val outcome: Outcome = Outcome.Unknown,
    /** ms from the glide until it was clear */
    val decidedAfter: Long = 0,
    /** text that was finally entered with the composition this glide is part of, null if it never was */
    @EncodeDefault val committed: String? = null,
    /** what user wanted to type, written down by hand later on */
    val wanted: String? = null,
    /** anything else user has to say about it */
    val note: String? = null
) {
    @Serializable
    data class Result(val keys: String, val text: String, val probability: Float)

    enum class Outcome {
        /** user went on, so it was probably right */
        Kept,

        /** taken back as a whole with the backspace key right after the glide */
        Undone,

        /** backspace later on, cursor moved, and the like */
        Corrected,

        /** nothing was entered */
        Failed,

        /** input field was left, or Rime entered the letters as they are */
        Unknown
    }

    val isAnnotated get() = wanted != null || note != null

    /** whether the parts that are read from imported files fit together */
    private val isValid
        get() = id.isNotEmpty() && x.isNotEmpty() && x.size == y.size && x.size == t.size &&
                keyX.size == LETTERS && keyY.size == LETTERS

    fun toJson() = json.encodeToString(serializer(), this)

    companion object {
        private const val LETTERS = 26
        private val json = Json { ignoreUnknownKeys = true }

        fun of(
            time: Long, path: GlidePath, layout: GlideLayout, grip: GlideGrip, context: GlideContext, results: List<GlideResult>
        ) = GlideRecord(
            id = UUID.randomUUID().toString(),
            version = BuildConfig.VERSION_NAME,
            time = time,
            x = List(path.size) { path.x[it].roundToInt() },
            y = List(path.size) { path.y[it].roundToInt() },
            t = path.t.take(path.size),
            keyWidth = layout.keyWidth.roundToInt(),
            keyHeight = layout.keyHeight.roundToInt(),
            keyX = layout.centerX.map { it.roundToInt() },
            keyY = layout.centerY.map { it.roundToInt() },
            landscape = grip.landscape,
            oneHanded = grip.oneHanded,
            leftHand = grip.leftHand,
            thumb = grip.thumb?.run { listOf(rootX, rootY, screenWidth).map { it.roundToInt() } },
            aux = context.aux.name,
            before = context.previousText,
            previousSyllable = context.previousSyllable,
            pendingInitial = if (context.pendingInitial == '\u0000') "" else context.pendingInitial.toString(),
            results = results.map { Result(it.keys, it.text, (it.probability * 10000).roundToInt() / 10000f) }
        )

        /** @return null if the line is damaged, for example because the app was killed, or something else */
        fun fromJson(line: String): GlideRecord? = runCatching {
            json.decodeFromString(serializer(), line)
        }.getOrNull()?.takeIf { it.isValid }
    }
}
