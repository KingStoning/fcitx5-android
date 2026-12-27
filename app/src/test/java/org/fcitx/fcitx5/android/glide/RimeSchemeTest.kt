/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide

import org.fcitx.fcitx5.android.input.glide.RimeScheme
import org.fcitx.fcitx5.android.input.glide.RimeSchemeReader
import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RimeSchemeTest {
    @get:Rule
    val folder = TemporaryFolder()

    // the symbol table contains both marks in every state
    private fun schema(vararg algebra: String, name: String = "万象拼音PRO") = buildString {
        append("__build_info:\n  rime_version: 1.16.1\npunctuator:\n  symbols:\n")
        append("    \"/3\": [\"Ⅲ\", \"ⅲ\", \"xform/Ⅲ//\"]\n")
        append("schema:\n  description: |\n    /flypy 小鹤双拼\n  name: \"$name\"\n  schema_id: wanxiang_pro\n")
        append("grammar:\n  collocation_max_length: 6\n  language: \"model\"\n")
        append("speller:\n  algebra:\n")
        algebra.forEach { append("    - \"$it\"\n") }
        append("  alphabet: zyxwvutsrqponmlkjihgfedcba\ntranslator:\n  - \"xform/Ⅲ//\"\n")
    }

    private fun detect(vararg algebra: String, id: String = "wanxiang_pro") =
        RimeScheme.detect(id, schema(*algebra).lineSequence())

    private val aux = "derive/^(.*?);([a-z])([a-z]).*\$/\$1\$2\$3/"

    @Test
    fun detection() {
        assertEquals(RimeScheme.Other, detect("xform/Ⅱ//", aux))
        assertEquals(RimeScheme.Flypy(GlideAux.Direct), detect("xform/a/b/", "xform/Ⅲ//", aux))
        assertEquals(RimeScheme.Flypy(GlideAux.Slash), detect("xform/Ⅲ//", aux, "xform/ⅲ//"))
        assertEquals(RimeScheme.Flypy(GlideAux.Off), detect("xform/Ⅲ//"))
        assertEquals(RimeScheme.Flypy(GlideAux.Off), detect("erase/^xx/", id = "double_pinyin_flypy"))
        assertEquals(RimeScheme.Flypy(GlideAux.Direct), detect("erase/^xx/", aux, id = "double_pinyin_flypy"))
        assertEquals(
            RimeScheme.Flypy(GlideAux.Slash),
            detect("erase/^xx/", aux, "xform/ⅲ//", id = "double_pinyin_flypy")
        )
        // truncated while deploying
        assertEquals(RimeScheme.Unknown, detect())
        assertEquals(RimeScheme.Unknown, RimeScheme.detect("wanxiang_pro", emptySequence()))
    }

    @Test
    fun commentsAndBlankLines() {
        val yaml = """
            schema:
              # display name

              name: "万象拼音PRO"
            grammar:
              # language model
              language: "model"
            speller:
              # comment before algebra

              algebra:
                # comment inside algebra
                - "xform/Ⅲ//"

                - "$aux"
              alphabet: zyxwvutsrqponmlkjihgfedcba
        """.trimIndent()
        assertEquals(RimeScheme.Flypy(GlideAux.Direct), RimeScheme.detect("wanxiang_pro", yaml.lineSequence()))
        assertEquals("万象拼音PRO", RimeScheme.schemaName(yaml.lineSequence()))
        assertEquals("model", RimeScheme.grammar(yaml.lineSequence()))
        val defaultYaml = """
            schema_list:
              # primary
              - schema: wanxiang_pro

              - schema: rime_ice
            switcher:
              - schema: x
        """.trimIndent()
        assertEquals(listOf("wanxiang_pro", "rime_ice"), RimeScheme.schemaList(defaultYaml.lineSequence()))
    }

    @Test
    fun otherFiles() {
        assertEquals(
            listOf("wanxiang_pro", "rime_ice"),
            RimeScheme.schemaList(
                "menu:\n  page_size: 6\nschema_list:\n  - schema: wanxiang_pro\n  - schema: rime_ice\nswitcher:\n  - schema: x"
                    .lineSequence()
            )
        )
        val user = "var:\n  last_build_time: 1766\n"
        assertNull(RimeScheme.selectedSchema(user.lineSequence()))
        assertEquals(
            "a",
            RimeScheme.selectedSchema("$user  previously_selected_schema: a".lineSequence())
        )
        assertEquals("万象拼音PRO", RimeScheme.schemaName(schema("x").lineSequence()))
    }

    @Test
    fun reader() {
        val reader = RimeSchemeReader(folder.root)
        assertEquals(RimeScheme.Unknown, reader.read().scheme)
        val build = folder.newFolder("build")
        val default = File(build, "default.yaml")
        default.writeText("schema_list:\n  - schema: wanxiang_pro\n")
        assertEquals(RimeScheme.Unknown, reader.read().scheme)
        val pro = File(build, "wanxiang_pro.schema.yaml")
        pro.writeText(schema("xform/Ⅱ//"))
        assertEquals(RimeScheme.Other, reader.read().scheme)
        // deployed again
        pro.writeText(schema("xform/Ⅲ//", aux))
        assertEquals(RimeScheme.Flypy(GlideAux.Direct), reader.read().scheme)

        File(build, "other.schema.yaml").writeText(schema("xform/Ⅱ//", name = "Other"))
        default.writeText("schema_list:\n  - schema: wanxiang_pro\n  - schema: other\n")
        assertEquals(RimeScheme.Flypy(GlideAux.Direct), reader.read().scheme)
        assertEquals(RimeScheme.Other, reader.read("Other").scheme)
        assertEquals(RimeScheme.Flypy(GlideAux.Direct), reader.read("万象拼音PRO").scheme)
        File(folder.root, "user.yaml").writeText("var:\n  previously_selected_schema: other\n")
        assertEquals(RimeScheme.Other, reader.read().scheme)
        assertEquals(RimeScheme.Other, reader.read("unknown").scheme)
    }

    @Test
    fun grammar() {
        val reader = RimeSchemeReader(folder.root)
        val build = folder.newFolder("build")
        File(build, "default.yaml").writeText("schema_list:\n  - schema: wanxiang_pro\n")
        val default = folder.newFile("${RimeSchemeReader.DEFAULT_GRAMMAR}.gram")
        assertEquals(default, reader.read().grammar)
        File(build, "wanxiang_pro.schema.yaml").writeText(schema("xform/Ⅲ//"))
        assertNull(reader.read().grammar)
        val configured = folder.newFile("model.gram")
        assertEquals(configured, reader.read().grammar)
    }
}
