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
        val previousSyllable: String = "",
        val auxCount: Int = 0,
        val slashAux: Boolean = false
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

    /**
     * Records a manually typed key while composing.
     *
     * @param mergedIntoPreviousSyllable true when Rime merged a lowercase letter into the
     * preceding complete syllable as a direct auxiliary code rather than opening a new syllable
     * segment in preedit.
     * @param openedNewSyllable true when Rime explicitly opened a new 1-letter syllable segment
     * (e.g. after a 1-letter slash-aux when the 2nd letter is not a valid aux extension).
     */
    fun onLetter(
        before: String,
        letter: Char,
        after: String,
        mergedIntoPreviousSyllable: Boolean = false,
        openedNewSyllable: Boolean = false
    ) {
        val s = stateAt(before)
        state = when {
            after.isEmpty() -> State("")
            !s.known -> State(after, known = false)
            letter == '/' -> {
                if (s.pendingInitial == NONE && s.previousSyllable.isNotEmpty() && s.auxCount == 0 && !s.slashAux) {
                    s.copy(signature = after, slashAux = true)
                } else {
                    State(after, known = false)
                }
            }
            letter in 'A'..'Z' -> {
                if (s.pendingInitial == NONE && s.previousSyllable.isNotEmpty() && s.auxCount < 2) {
                    val nextAux = s.auxCount + 1
                    s.copy(signature = after, auxCount = nextAux, slashAux = s.slashAux && nextAux < 2)
                } else {
                    State(after, known = false)
                }
            }
            letter !in 'a'..'z' -> State(after, known = false)
            s.pendingInitial != NONE ->
                State(after, previousSyllable = "${s.pendingInitial}$letter")
            s.slashAux && s.previousSyllable.isNotEmpty() && s.auxCount < 2 && !(s.auxCount == 1 && openedNewSyllable) -> {
                val nextAux = s.auxCount + 1
                s.copy(signature = after, auxCount = nextAux, slashAux = nextAux < 2)
            }
            mergedIntoPreviousSyllable && s.previousSyllable.isNotEmpty() && s.auxCount < 2 -> {
                val nextAux = s.auxCount + 1
                s.copy(signature = after, auxCount = nextAux, slashAux = false)
            }
            else -> s.copy(signature = after, pendingInitial = letter, auxCount = 0, slashAux = false)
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
        val prevSyl = lastSyllable(beforeGlide.pendingInitial, result)
        val trailingAux = if (prevSyl.isNotEmpty()) {
            result.keys.takeLastWhile { it in 'A'..'Z' }.length.coerceAtMost(2)
        } else {
            0
        }
        state = State(after, previousSyllable = prevSyl, auxCount = trailingAux)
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
