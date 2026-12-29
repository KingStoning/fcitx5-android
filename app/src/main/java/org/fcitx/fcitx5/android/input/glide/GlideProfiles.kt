/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideProfile
import org.fcitx.fcitx5.android.input.glide.decoder.GlideRecentWords

/**
 * User's finger habits, one [GlideProfile] per [GlideGrip]. It's only statistics, there's nothing
 * about what has been typed. That's in [recentWords], which is never saved.
 * Everything here happens in [GlideEngineHolder.dispatcher].
 */
object GlideProfiles {
    private const val FILE = "glide_profile"
    private const val PORTRAIT = "portrait"
    private const val PORTRAIT_THUMB = "portrait_thumb"
    private const val PORTRAIT_LEFT_THUMB = "portrait_left_thumb"
    private const val PORTRAIT_ONE_HANDED_RIGHT = "portrait_one_handed_right"
    private const val PORTRAIT_ONE_HANDED_LEFT = "portrait_one_handed_left"
    private const val LANDSCAPE = "landscape"
    private val THUMBS = listOf(
        PORTRAIT_THUMB,
        PORTRAIT_LEFT_THUMB,
        PORTRAIT_ONE_HANDED_RIGHT,
        PORTRAIT_ONE_HANDED_LEFT
    )
    private val KEYS = THUMBS + PORTRAIT + LANDSCAPE

    // milliseconds
    private const val SAVE_DELAY = 5000L

    private val scope = CoroutineScope(SupervisorJob() + GlideEngineHolder.dispatcher)

    private var prefs: SharedPreferences? = null
    private val profiles = mutableMapOf<String, GlideProfile>()
    private var saveJob: Job? = null

    val recentWords = GlideRecentWords()

    /** must be called in [GlideEngineHolder.dispatcher] */
    fun get(context: Context, grip: GlideGrip) = get(
        context,
        when {
            grip.landscape -> LANDSCAPE
            grip.thumb != null && grip.oneHanded ->
                if (grip.leftHand) PORTRAIT_ONE_HANDED_LEFT else PORTRAIT_ONE_HANDED_RIGHT
            grip.thumb != null ->
                if (grip.leftHand) PORTRAIT_LEFT_THUMB else PORTRAIT_THUMB
            else -> PORTRAIT
        }
    )

    private fun get(context: Context, key: String): GlideProfile = profiles.getOrPut(key) {
        val saved = prefs(context).getString(key, null)
        // most of what is known about the finger is still true with another grip
        if (saved == null && key in THUMBS) get(context, PORTRAIT).forThumb()
        else GlideProfile.decode(saved.orEmpty())
    }

    private fun prefs(context: Context) = prefs
        ?: context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .also { prefs = it }

    /** @param remember the word, too */
    fun learn(context: Context, observation: GlideObservation, remember: Boolean) {
        val appContext = context.applicationContext
        scope.launch {
            observation.run {
                get(appContext, grip).observe(
                    path, layout, keys, confirmed, probability, grip.thumb, auxEnabled = auxEnabled
                )
                if (remember) recentWords.observe(keys, confirmed, probability)
            }
            saveJob?.cancel()
            saveJob = scope.launch {
                delay(SAVE_DELAY)
                prefs(appContext).edit {
                    profiles.forEach { (key, profile) -> putString(key, profile.encode()) }
                }
            }
        }
    }

    /** Must be called when a glide that was read as [keys] was undone, or replaced by another result */
    fun reject(keys: String) {
        scope.launch { recentWords.reject(keys) }
    }

    /** @return number of glides that have been learned from */
    suspend fun count(context: Context): Int = withContext(GlideEngineHolder.dispatcher) {
        KEYS.sumOf { get(context, it).count }
    }

    suspend fun reset(context: Context) = withContext(GlideEngineHolder.dispatcher) {
        saveJob?.cancel()
        profiles.clear()
        recentWords.clear()
        prefs(context).edit { clear() }
    }
}
