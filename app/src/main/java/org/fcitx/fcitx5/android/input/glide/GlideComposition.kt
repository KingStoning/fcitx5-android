/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult

/**
 * Keeps track of syllable boundaries in the running composition. Compositions are identified by
 * the signature that [org.fcitx.fcitx5.android.core.FcitxAPI.replaceComposition] returns.
 * Whenever something else has changed the composition, nothing is known about it.
 */
class GlideComposition {
    private data class State(
        val signature: String,
        val known: Boolean = true,
        val pendingInitial: Char = NONE,
        val previousSyllable: String = ""
    )

    /** the glide that produced current composition */
    class Glide(val keys: String, val signature: String)

    private var state = State("")
    private var beforeGlide = State("")

    var lastGlide: Glide? = null
        private set

    private fun stateAt(signature: String) = when (signature) {
        state.signature -> state
        "" -> State("")
        else -> State(signature, known = false)
    }

    fun context(signature: String, aux: GlideAux, previousText: String = ""): GlideContext {
        val s = stateAt(signature)
        return GlideContext(aux, s.pendingInitial, s.previousSyllable, previousText)
    }

    fun onLetter(before: String, letter: Char, after: String) {
        val s = stateAt(before)
        state = when {
            after.isEmpty() -> State("")
            !s.known -> State(after, known = false)
            letter in 'A'..'Z' && s.pendingInitial == NONE && s.previousSyllable.isNotEmpty() ->
                s.copy(signature = after)
            letter !in 'a'..'z' -> State(after, known = false)
            s.pendingInitial == NONE -> s.copy(signature = after, pendingInitial = letter)
            else -> State(after, previousSyllable = "${s.pendingInitial}$letter")
        }
        lastGlide = null
    }

    fun onGlide(before: String, result: GlideResult, after: String) {
        beforeGlide = stateAt(before)
        applyGlide(result, after)
    }

    /** last glide was replaced with another [result] */
    fun onReplace(result: GlideResult, after: String) = applyGlide(result, after)

    private fun applyGlide(result: GlideResult, after: String) {
        if (after.isEmpty()) {
            state = State("")
            lastGlide = null
            return
        }
        state = State(after, previousSyllable = lastSyllable(beforeGlide.pendingInitial, result))
        lastGlide = Glide(result.keys, after)
    }

    /** last glide was removed */
    fun onUndo(after: String) {
        state = when {
            after == beforeGlide.signature -> beforeGlide
            after.isEmpty() -> State("")
            else -> State(after, known = false)
        }
        lastGlide = null
    }

    fun forgetGlide() {
        lastGlide = null
    }

    companion object {
        private const val NONE = '\u0000'

        /**
         * @return empty string if it's unknown
         */
        fun lastSyllable(pendingInitial: Char, result: GlideResult): String {
            // auxiliary codes aren't lowercase
            val letters = result.keys.filter { it in 'a'..'z' }
            // a lone letter in front is the second one of the pending syllable
            val all = if (letters.length % 2 != 0 && pendingInitial != NONE) pendingInitial + letters else letters
            return if (all.length % 2 == 0) all.takeLast(2) else ""
        }
    }
}
