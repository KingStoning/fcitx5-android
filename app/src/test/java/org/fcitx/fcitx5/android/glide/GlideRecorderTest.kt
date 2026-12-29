/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide

import org.fcitx.fcitx5.android.glide.decoder.TestFinger
import org.fcitx.fcitx5.android.input.glide.GlideGrip
import org.fcitx.fcitx5.android.input.glide.GlideRecord
import org.fcitx.fcitx5.android.input.glide.GlideRecord.Outcome
import org.fcitx.fcitx5.android.input.glide.GlideRecordFiles
import org.fcitx.fcitx5.android.input.glide.GlideRecorder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult
import org.junit.Assert
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class GlideRecorderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val records = ArrayList<GlideRecord>()
    private val recorder = GlideRecorder(now = { 1500 }) { records += it }

    private fun record(keys: String, time: Long = 1000) = GlideRecord.of(
        time, TestFinger.draw(keys.lowercase()), TestFinger.layout, GlideGrip(false, TestFinger.rightThumb),
        GlideContext(GlideAux.Direct, previousText = "时间的"),
        listOf(GlideResult(keys, "消逝", 1f, 0.61234f), GlideResult("xnuz", "销售", 2f, 0.3f))
    ).copy(entered = keys, offered = listOf(1))

    @Test
    fun offeredButNotPicked() {
        recorder.onGlide(record("xnuiZ"), "a").visible = 1
        Assert.assertTrue(records.isEmpty())
        recorder.onCommit("消逝", "")
        val r = records.single()
        Assert.assertEquals(Outcome.Kept, r.outcome)
        Assert.assertEquals(1, r.visible)
        Assert.assertEquals(emptyList<String>(), r.picked)
        Assert.assertEquals("消逝", r.committed)
        Assert.assertEquals(500, r.decidedAfter)
    }

    @Test
    fun picked() {
        recorder.onGlide(record("xnuiZ"), "a")
        recorder.onPick("xnuz", "b")
        recorder.onCommit("销售", "")
        Assert.assertEquals(listOf("xnuz"), records.single().picked)
        Assert.assertEquals("销售", records.single().committed)
    }

    @Test
    fun undoneAndRepeated() {
        recorder.onGlide(record("uijm"), "a")
        recorder.onGlide(record("xnuz"), "b")
        recorder.onUndo()
        // it's clear what has become of this one, but not of the first
        Assert.assertEquals("xnuz" to Outcome.Undone, records.single().run { entered to outcome })
        recorder.onGlide(record("xnuiZ"), "c")
        recorder.onCommit("时间消逝", "")
        Assert.assertEquals(listOf("xnuz", "uijm", "xnuiZ"), records.map { it.entered })
        Assert.assertEquals(listOf(null, "时间消逝", "时间消逝"), records.map { it.committed })
    }

    @Test
    fun correctedLater() {
        recorder.onGlide(record("uijm"), "a")
        recorder.onCorrect()
        recorder.onContinue()
        recorder.onCommit("时间", "")
        Assert.assertEquals(Outcome.Corrected, records.single().outcome)
        Assert.assertEquals("时间", records.single().committed)
    }

    @Test
    fun leftOrRaw() {
        recorder.onGlide(record("uijm"), "a")
        recorder.onReset()
        recorder.onGlide(record("uijm"), "a")
        recorder.onCommit("uijm", "")
        Assert.assertEquals(listOf(Outcome.Unknown, Outcome.Unknown), records.map { it.outcome })
        Assert.assertEquals(listOf(null, "uijm"), records.map { it.committed })
    }

    @Test
    fun textFromSomethingElse() {
        recorder.onGlide(record("uijm"), "a")
        recorder.onCommit("别的", "a")
        Assert.assertTrue(records.isEmpty())
    }

    @Test
    fun failureAndDiscard() {
        recorder.onFailure(record("uijm").copy(entered = null))
        Assert.assertEquals(Outcome.Failed, records.single().outcome)
        recorder.onGlide(record("uijm"), "a")
        recorder.discard()
        recorder.onReset()
        Assert.assertEquals(1, records.size)
    }

    @Test
    fun survivesJson() {
        val original = record("xnuiZ").copy(wanted = "消逝")
        val line = original.toJson()
        Assert.assertFalse('\n' in line)
        // that nothing was picked must be in the file even though it's the default
        Assert.assertTrue("\"picked\":[]" in line)
        Assert.assertEquals(original, GlideRecord.fromJson(line))
        Assert.assertNull(GlideRecord.fromJson(line.dropLast(10)))
        Assert.assertEquals(listOf(1080, 697, 1080), original.thumb)
    }

    private fun files(name: String, records: Int = 3) =
        GlideRecordFiles(folder.root.resolve(name), maxSize = record("uijm").toJson().length * records.toLong())

    private fun exported(files: GlideRecordFiles, annotated: Boolean = false) =
        ByteArrayOutputStream().also { files.export(it, annotated) }.toString("UTF-8").lines().filter { it.isNotEmpty() }

    @Test
    fun filesDropTheOldest() {
        val files = files("a")
        Assert.assertEquals(0, files.count())
        for (i in 1..20) files.append(record("uijm", time = i.toLong()))
        Assert.assertTrue("${files.count()}", files.count() in 3..8)
        Assert.assertEquals(listOf(20L, 19L), files.latest(2).map { it.time })
        Assert.assertEquals(files.count(), exported(files).size)
        files.clear()
        Assert.assertEquals(0, files.count())
    }

    @Test
    fun annotatedRecordsStay() {
        val files = files("a")
        val first = record("xnuz", time = 1)
        files.append(first)
        files.append(record("uijm", time = 2))
        files.change(first.id) { it.copy(wanted = "消逝", note = "带\"wanted\":\"引号") }
        for (i in 3..20) files.append(record("uijm", time = i.toLong()))
        val annotated = files.latest(9, annotated = true).single()
        Assert.assertEquals(first.copy(wanted = "消逝", note = "带\"wanted\":\"引号"), annotated)
        Assert.assertEquals(1, files.count(annotated = true))
        Assert.assertEquals(1, exported(files, annotated = true).size)
        // taking it back
        files.change(first.id) { it.copy(wanted = null, note = null) }
        Assert.assertEquals(0, files.count(annotated = true))
        val count = files.count()
        files.change(first.id) { null }
        files.change("something else") { null }
        Assert.assertEquals(count - 1, files.count())
    }

    @Test
    fun importMergesByTime() {
        val a = files("a", records = 100)
        val b = files("b", records = 100)
        val shared = record("uijm", time = 5)
        for (r in listOf(record("a", 1), shared, record("c", 9))) a.append(r)
        for (r in listOf(record("b", 3), shared.copy(wanted = "时间"))) b.append(r)
        val lines = exported(b).mapNotNull(GlideRecord::fromJson)
        Assert.assertEquals(2, a.merge(lines))
        Assert.assertEquals(listOf(9L, 5L, 3L, 1L), a.latest(9).map { it.time })
        Assert.assertEquals("时间", a.latest(9)[1].wanted)
        // nothing new, and the annotation must not get lost
        Assert.assertEquals(0, a.merge(lines + shared))
        Assert.assertEquals(1, a.count(annotated = true))
    }

    @Test
    fun rejectsOtherFiles() {
        val good = record("uijm")
        for (line in listOf("", "{}", "hello", good.copy(id = "").toJson(), good.copy(t = listOf(1)).toJson(), good.copy(keyX = emptyList()).toJson())) {
            Assert.assertNull(line, GlideRecord.fromJson(line))
        }
    }
}
