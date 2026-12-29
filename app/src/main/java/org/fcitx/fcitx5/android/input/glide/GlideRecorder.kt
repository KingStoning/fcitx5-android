/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

/**
 * Finds out what user does with the results of glides. A record is complete, and passed to [onComplete], when the
 * composition was entered or dropped, or as soon as the glide was undone.
 *
 * Unlike [GlideObserver], which only cares about glides that can be learned from, this one also keeps those that
 * went wrong. Not thread safe except for [Entry.visible].
 */
class GlideRecorder(
    private val now: () -> Long = System::currentTimeMillis,
    private val onComplete: (GlideRecord) -> Unit
) {
    class Entry(internal var record: GlideRecord) {
        /** may be set from another thread when the results are on the screen */
        @Volatile
        var visible = 0
        internal var decided = false
    }

    /** glides of the current composition */
    private val entries = ArrayList<Entry>()

    /** signature of the composition right after the last glide */
    private var signature = ""

    private val last get() = entries.lastOrNull()?.takeIf { !it.decided }

    fun onGlide(record: GlideRecord, signature: String): Entry {
        decide(GlideRecord.Outcome.Kept)
        if (entries.size == MAX_ENTRIES) complete(entries.removeAt(0), null)
        this.signature = signature
        return Entry(record).also { entries += it }
    }

    /** nothing was found, or Rime did not take it */
    fun onFailure(record: GlideRecord) {
        decide(GlideRecord.Outcome.Kept)
        onComplete(record.copy(outcome = GlideRecord.Outcome.Failed))
    }

    /** user has tapped another result */
    fun onPick(keys: String, signature: String) {
        val entry = last ?: return
        entry.record = entry.record.run { copy(picked = picked + keys) }
        this.signature = signature
    }

    fun onUndo() {
        val entry = last ?: return
        decide(GlideRecord.Outcome.Undone)
        entries.remove(entry)
        complete(entry, null)
    }

    /** user continues with something that isn't a correction */
    fun onContinue() = decide(GlideRecord.Outcome.Kept)

    fun onCorrect() = decide(GlideRecord.Outcome.Corrected)

    /** @param signature of the composition after that. If it's still the same, [text] comes from something else */
    fun onCommit(text: String, signature: String) {
        if (entries.isEmpty() || last != null && signature == this.signature) return
        // more of it is still to come
        if (signature.isNotEmpty() && text.isEmpty()) return
        val isRaw = text.isEmpty() || text.any { it in 'a'..'z' || it in 'A'..'Z' }
        decide(if (isRaw) GlideRecord.Outcome.Unknown else GlideRecord.Outcome.Kept)
        completeAll(text.ifEmpty { null })
    }

    /** the composition is gone */
    fun onReset() {
        decide(GlideRecord.Outcome.Unknown)
        completeAll(null)
    }

    /** drop everything, user doesn't want records any more */
    fun discard() = entries.clear()

    private fun decide(outcome: GlideRecord.Outcome) {
        val entry = last ?: return
        entry.decided = true
        entry.record = entry.record.run { copy(outcome = outcome, decidedAfter = now() - time) }
    }

    private fun completeAll(committed: String?) {
        entries.forEach { complete(it, committed) }
        entries.clear()
    }

    private fun complete(entry: Entry, committed: String?) =
        onComplete(entry.record.copy(visible = entry.visible, committed = committed))

    companion object {
        private const val MAX_ENTRIES = 32
    }
}
