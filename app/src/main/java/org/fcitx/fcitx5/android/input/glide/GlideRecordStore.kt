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
import java.io.OutputStream

/**
 * Files with a [GlideRecord] in each line. The older one is deleted when the newer one is full, so that they never take
 * more than twice [maxSize]. Not thread safe
 */
class GlideRecordFiles(private val dir: File, private val maxSize: Long = 8L shl 20) {
    private val newer = File(dir, "records.jsonl")
    private val older = File(dir, "records.old.jsonl")

    private val files get() = listOf(older, newer).filter { it.isFile }

    fun append(line: String) {
        dir.mkdirs()
        if (newer.length() >= maxSize) {
            older.delete()
            if (!newer.renameTo(older)) newer.delete()
        }
        newer.appendText(line + "\n")
    }

    fun count() = files.sumOf { file -> file.useLines { it.count() } }

    /** the latest ones, newest first */
    fun latest(limit: Int): List<GlideRecord> {
        val lines = ArrayDeque<String>()
        for (file in files) file.useLines {
            for (line in it) {
                if (lines.size == limit) lines.removeFirst()
                lines += line
            }
        }
        return lines.reversed().mapNotNull(GlideRecord::fromJson)
    }

    fun export(output: OutputStream) = files.forEach { file -> file.inputStream().use { it.copyTo(output) } }

    fun clear() = files.forEach { it.delete() }
}

/**
 * Traces, results and text of glides, for finding out why some of them are not recognized. This is what the user types,
 * so it's only written when the user has turned it on, never leaves the device unless exported by hand, and is neither
 * part of backups nor of exported user data.
 */
object GlideRecordStore {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private fun files(context: Context) = GlideRecordFiles(File(context.noBackupFilesDir, "glide_records"))

    fun append(context: Context, record: GlideRecord) {
        val appContext = context.applicationContext
        scope.launch {
            try {
                files(appContext).append(record.toJson())
            } catch (e: IOException) {
                Timber.w(e, "Cannot write glide record")
            }
        }
    }

    suspend fun count(context: Context) = withContext(dispatcher) { files(context).count() }

    suspend fun latest(context: Context, limit: Int) = withContext(dispatcher) { files(context).latest(limit) }

    suspend fun export(context: Context, output: OutputStream) = withContext(dispatcher) { files(context).export(output) }

    suspend fun clear(context: Context) = withContext(dispatcher) { files(context).clear() }
}
