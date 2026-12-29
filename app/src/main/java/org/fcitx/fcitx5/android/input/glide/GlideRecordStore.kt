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
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Files with a [GlideRecord] in each line, in the order of time. The older one is dropped when the newer one is full, so
 * that they don't take more than twice [maxSize], except for records that user has annotated: these stay until they are
 * deleted by hand. Not thread safe
 */
class GlideRecordFiles(private val dir: File, private val maxSize: Long = 8L shl 20) {
    private val newer = File(dir, "records.jsonl")
    private val older = File(dir, "records.old.jsonl")
    private val temporary = File(dir, "records.tmp")

    private val files get() = listOf(older, newer).filter { it.isFile }

    /** Quotes inside of texts are escaped, so this can't be part of one */
    private fun isAnnotated(line: String) = "\"wanted\":\"" in line || "\"note\":\"" in line

    private inline fun forEachLine(action: (String) -> Unit) =
        files.forEach { file -> file.useLines { it.forEach(action) } }

    fun append(record: GlideRecord) {
        dir.mkdirs()
        if (newer.length() >= maxSize) {
            temporary.bufferedWriter().use { writer ->
                if (older.isFile) older.useLines { lines ->
                    lines.filter(::isAnnotated).forEach { writer.appendLine(it) }
                }
                newer.useLines { lines -> lines.forEach { writer.appendLine(it) } }
            }
            replace(older)
            newer.delete()
        }
        newer.appendText(record.toJson() + "\n")
    }

    private fun replace(file: File) {
        if (!temporary.renameTo(file)) throw IOException("Cannot replace ${file.name}")
    }

    fun count(annotated: Boolean = false): Int {
        var count = 0
        forEachLine { if (!annotated || isAnnotated(it)) count++ }
        return count
    }

    /** the latest ones, newest first */
    fun latest(limit: Int, annotated: Boolean = false): List<GlideRecord> {
        val lines = ArrayDeque<String>()
        forEachLine {
            if (annotated && !isAnnotated(it)) return@forEachLine
            if (lines.size == limit) lines.removeFirst()
            lines += it
        }
        return lines.reversed().mapNotNull(GlideRecord::fromJson)
    }

    fun export(output: OutputStream, annotated: Boolean = false) {
        val writer = output.bufferedWriter()
        forEachLine { if (!annotated || isAnnotated(it)) writer.appendLine(it) }
        writer.flush()
    }

    /** @param change returns the record that replaces the one with this [id], or null to delete it */
    fun change(id: String, change: (GlideRecord) -> GlideRecord?) {
        for (file in files) {
            var found = false
            temporary.bufferedWriter().use { writer ->
                file.useLines { lines ->
                    for (line in lines) {
                        // don't parse them all
                        val record = if (found || id !in line) null else GlideRecord.fromJson(line)
                        if (record?.id == id) {
                            found = true
                            change(record)?.let { writer.appendLine(it.toJson()) }
                        } else writer.appendLine(line)
                    }
                }
            }
            if (found) return replace(file)
            temporary.delete()
        }
    }

    /**
     * Those that are here already are only replaced if the other ones are annotated and these are not
     * @return number of records that are new or have changed
     */
    fun merge(records: List<GlideRecord>): Int {
        if (records.isEmpty()) return 0
        dir.mkdirs()
        val all = LinkedHashMap<String, Line>()
        forEachLine { line -> GlideRecord.fromJson(line)?.let { all[it.id] = Line(it.time, it.isAnnotated, line) } }
        var changed = 0
        for (record in records) {
            val old = all[record.id]
            if (old != null && (old.isAnnotated || !record.isAnnotated)) continue
            all[record.id] = Line(record.time, record.isAnnotated, record.toJson())
            changed++
        }
        if (changed == 0) return 0
        var size = 0L
        val newLines = ArrayList<Line>()
        val oldLines = ArrayList<Line>()
        for (line in all.values.sortedByDescending { it.time }) {
            // characters of 1 to 3 bytes, close enough
            size += line.text.length
            if (size < maxSize) newLines += line
            else if (size < 2 * maxSize || line.isAnnotated) oldLines += line
        }
        for ((file, lines) in listOf(older to oldLines, newer to newLines)) {
            temporary.bufferedWriter().use { writer -> lines.asReversed().forEach { writer.appendLine(it.text) } }
            replace(file)
        }
        return changed
    }

    private class Line(val time: Long, val isAnnotated: Boolean, val text: String)

    fun clear() = files.forEach { it.delete() }
}

/**
 * Traces, results and text of glides, for finding out why some of them are not recognized. This is what the user types,
 * so it's only written when the user has turned it on, never leaves the device unless exported by hand, and is neither
 * part of backups nor of exported user data.
 */
object GlideRecordStore {
    /** Those of one-handed mode have their own files, because the keyboard and the finger are different there */
    enum class Selection { All, Normal, OneHanded, Annotated }

    class Counts(val normal: Int, val oneHanded: Int, val annotated: Int)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** a file may come from anywhere */
    private const val MAX_IMPORTED = 50000
    private const val MAX_LINE = 200000

    private fun files(context: Context, oneHanded: Boolean) =
        GlideRecordFiles(File(context.noBackupFilesDir, "glide_records/${if (oneHanded) "one_handed" else "normal"}"))

    private fun files(context: Context, selection: Selection) = when (selection) {
        Selection.Normal -> listOf(files(context, false))
        Selection.OneHanded -> listOf(files(context, true))
        Selection.All, Selection.Annotated -> listOf(files(context, false), files(context, true))
    }

    fun append(context: Context, record: GlideRecord) {
        val appContext = context.applicationContext
        scope.launch {
            try {
                files(appContext, record.oneHanded).append(record)
            } catch (e: IOException) {
                Timber.w(e, "Cannot write glide record")
            }
        }
    }

    suspend fun count(context: Context) = withContext(dispatcher) {
        val normal = files(context, false)
        val oneHanded = files(context, true)
        Counts(normal.count(), oneHanded.count(), normal.count(annotated = true) + oneHanded.count(annotated = true))
    }

    suspend fun latest(context: Context, selection: Selection, limit: Int) = withContext(dispatcher) {
        files(context, selection)
            .flatMap { it.latest(limit, annotated = selection == Selection.Annotated) }
            .sortedByDescending { it.time }
            .take(limit)
    }

    suspend fun export(context: Context, selection: Selection, output: OutputStream) = withContext(dispatcher) {
        files(context, selection).forEach { it.export(output, annotated = selection == Selection.Annotated) }
    }

    /**
     * Adds the records of an exported file to those that are here, each to its own group
     * @return number of records that were added
     * @throws IOException if there are none in the file
     */
    suspend fun import(context: Context, input: InputStream): Int = withContext(dispatcher) {
        val records = input.bufferedReader().useLines { lines ->
            lines.filter { it.length <= MAX_LINE }.mapNotNull(GlideRecord::fromJson).take(MAX_IMPORTED).toList()
        }
        if (records.isEmpty()) throw IOException("No glide records")
        records.groupBy { it.oneHanded }.entries.sumOf { (oneHanded, group) ->
            files(context, oneHanded).merge(group)
        }
    }

    suspend fun annotate(context: Context, record: GlideRecord, wanted: String, note: String) = withContext(dispatcher) {
        files(context, record.oneHanded).change(record.id) {
            it.copy(wanted = wanted.trim().ifEmpty { null }, note = note.trim().ifEmpty { null })
        }
    }

    suspend fun delete(context: Context, record: GlideRecord) = withContext(dispatcher) {
        files(context, record.oneHanded).change(record.id) { null }
    }

    suspend fun clear(context: Context, selection: Selection) = withContext(dispatcher) {
        require(selection != Selection.Annotated)
        files(context, selection).forEach { it.clear() }
    }
}
