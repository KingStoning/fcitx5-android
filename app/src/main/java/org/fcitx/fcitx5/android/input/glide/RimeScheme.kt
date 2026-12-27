/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import java.io.File
import java.io.IOException

/**
 * What glide typing needs to know about the schema Rime has deployed
 */
sealed interface RimeScheme {
    /** never deployed, being deployed, or not readable */
    data object Unknown : RimeScheme

    /** something, but not 小鹤双拼 */
    data object Other : RimeScheme

    data class Flypy(val aux: GlideAux) : RimeScheme

    companion object {
        // 万象拼音 PRO marks the active branches of its spelling rules with these items
        private val FLYPY_MARKS = listOf("xform/Ⅲ//", "xform/\\u2162//")
        private val SLASH_MARKS = listOf("xform/ⅲ//", "xform/\\u2172//")
        private const val AUX_RULE = ";([a-z])([a-z])"

        // schemas without marks, which may still have auxiliary codes patched into algebra
        private val FLYPY_SCHEMAS = listOf("double_pinyin_flypy", "flypy")

        /**
         * @param id of the schema
         * @param lines of `build/<id>.schema.yaml`, which has been normalized by Rime
         */
        fun detect(id: String, lines: Sequence<String>): RimeScheme {
            val algebra = list(lines, "speller", "algebra") ?: return Unknown
            return when {
                algebra.any { it in FLYPY_MARKS } || id in FLYPY_SCHEMAS -> Flypy(
                    when {
                        algebra.any { it in SLASH_MARKS } -> GlideAux.Slash
                        algebra.any { AUX_RULE in it } -> GlideAux.Direct
                        else -> GlideAux.Off
                    }
                )
                else -> Other
            }
        }

        /** ids in `build/default.yaml` */
        fun schemaList(lines: Sequence<String>): List<String> =
            list(lines, "schema_list", null).orEmpty().mapNotNull { it.valueOf("schema") }

        /** the schema user has selected according to `user.yaml`, if any */
        fun selectedSchema(lines: Sequence<String>): String? =
            section(lines, "var").firstNotNullOfOrNull { it.valueOf("previously_selected_schema") }

        /** the name shown to users in `build/<id>.schema.yaml` */
        fun schemaName(lines: Sequence<String>): String? =
            section(lines, "schema").firstNotNullOfOrNull { it.valueOf("name") }

        /** name of the language model in `build/<id>.schema.yaml` */
        fun grammar(lines: Sequence<String>): String? =
            section(lines, "grammar").firstNotNullOfOrNull { it.valueOf("language") }

        private fun section(lines: Sequence<String>, key: String) = lines
            .dropWhile { it.trimEnd() != "$key:" }
            .drop(1)
            .takeWhile {
                it.isBlank() || it.startsWith(' ') || it.startsWith('-') || it.trimStart().startsWith('#')
            }

        private fun list(lines: Sequence<String>, key: String, child: String?): List<String>? {
            var items = section(lines, key)
            if (child != null) {
                items = items.dropWhile { it.trimEnd() != "  $child:" }.drop(1)
            }
            return items
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith('#') }
                .takeWhile { it.startsWith("- ") }
                .map { it.substring(2).trim().unquote() }
                .toList()
                .ifEmpty { null }
        }

        private fun String.unquote() =
            if (length >= 2 && first() == last() && (first() == '"' || first() == '\'')) {
                substring(1, length - 1)
            } else this

        private fun String.valueOf(key: String): String? = trim()
            .takeIf { it.startsWith("$key:") }
            ?.substring(key.length + 1)?.trim()?.unquote()
            ?.takeIf { it.isNotEmpty() }
    }
}

/**
 * @param grammar the language model if it's there
 */
data class RimeSetup(val scheme: RimeScheme, val grammar: File?)

/**
 * Finds out which [RimeSetup] is in use, reads files only when they have changed.
 * @param dir Rime's user data directory
 */
class RimeSchemeReader(private val dir: File) {
    private data class Stamp(val file: File, val modified: Long, val size: Long)

    private class Entry<T>(val stamp: Stamp, val value: T)

    private var schemas: Entry<List<String>>? = null
    private var selected: Entry<String?>? = null
    private val names = mutableMapOf<String, Entry<String?>>()
    private var scheme: Entry<RimeScheme>? = null
    private var grammar: Entry<String?>? = null

    /**
     * Does file I/O, don't call it in main thread
     * @param name of the running schema if it's known
     */
    @Synchronized
    fun read(name: String? = null): RimeSetup = try {
        schemas = read(File(dir, "build/default.yaml"), schemas, RimeScheme::schemaList)
        selected = read(File(dir, "user.yaml"), selected, RimeScheme::selectedSchema)
        val list = schemas?.value.orEmpty()
        val id = list.takeIf { it.size > 1 && name != null }?.find { schemaName(it) == name }
            ?: selected?.value?.takeIf { it in list }
            ?: list.firstOrNull()
        scheme = id?.let { read(schemaFile(it), scheme) { lines -> RimeScheme.detect(it, lines) } }
        grammar = id?.let { read(schemaFile(it), grammar, RimeScheme::grammar) }
        RimeSetup(scheme?.value ?: RimeScheme.Unknown, findGrammar())
    } catch (_: IOException) {
        // may happen while Rime is deploying
        RimeSetup(RimeScheme.Unknown, null)
    }

    private fun findGrammar() =
        File(dir, "${grammar?.value ?: DEFAULT_GRAMMAR}.gram").takeIf { it.isFile }

    private fun schemaFile(id: String) = File(dir, "build/$id.schema.yaml")

    private fun schemaName(id: String): String? {
        val entry = read(schemaFile(id), names[id], RimeScheme::schemaName) ?: return null
        names[id] = entry
        return entry.value
    }

    private fun <T> read(file: File, cached: Entry<T>?, parse: (Sequence<String>) -> T): Entry<T>? {
        if (!file.isFile) return null
        val stamp = Stamp(file, file.lastModified(), file.length())
        if (cached?.stamp == stamp) return cached
        return Entry(stamp, file.useLines { parse(it) })
    }

    companion object {
        /** relative to app's external files directory */
        const val RIME_DIR = "data/rime"

        /** the one for 万象拼音 */
        const val DEFAULT_GRAMMAR = "wanxiang-lts-zh-hans"
    }
}
