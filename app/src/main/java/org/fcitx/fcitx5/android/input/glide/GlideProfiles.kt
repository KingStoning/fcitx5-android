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
 * User's finger habits, one [GlideProfile] per orientation. It's only statistics, there's nothing
 * about what has been typed. That's in [recentWords], which is never saved.
 * Everything here happens in [GlideEngineHolder.dispatcher].
 */
object GlideProfiles {
    private const val FILE = "glide_profile"
    private const val PORTRAIT = "portrait"
    private const val LANDSCAPE = "landscape"

    // milliseconds
    private const val SAVE_DELAY = 5000L

    private val scope = CoroutineScope(SupervisorJob() + GlideEngineHolder.dispatcher)

    private var prefs: SharedPreferences? = null
    private val profiles = mutableMapOf<String, GlideProfile>()
    private var saveJob: Job? = null

    val recentWords = GlideRecentWords()

    /** must be called in [GlideEngineHolder.dispatcher] */
    fun get(context: Context, landscape: Boolean): GlideProfile {
        val key = if (landscape) LANDSCAPE else PORTRAIT
        return profiles.getOrPut(key) {
            GlideProfile.decode(prefs(context).getString(key, null).orEmpty())
        }
    }

    private fun prefs(context: Context) = prefs
        ?: context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .also { prefs = it }

    /** @param remember the word, too */
    fun learn(context: Context, observation: GlideObservation, remember: Boolean) {
        val appContext = context.applicationContext
        scope.launch {
            observation.run {
                get(appContext, landscape).observe(path, layout, keys, confirmed, probability)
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

    /** @return number of glides that have been learned from */
    suspend fun count(context: Context): Int = withContext(GlideEngineHolder.dispatcher) {
        get(context, landscape = false).count + get(context, landscape = true).count
    }

    suspend fun reset(context: Context) = withContext(GlideEngineHolder.dispatcher) {
        saveJob?.cancel()
        profiles.clear()
        recentWords.clear()
        prefs(context).edit { clear() }
    }
}
