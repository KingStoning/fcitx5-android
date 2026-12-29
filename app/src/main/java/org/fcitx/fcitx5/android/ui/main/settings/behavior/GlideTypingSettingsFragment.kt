/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.GetContent
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.input.glide.GlideEngineHolder
import org.fcitx.fcitx5.android.input.glide.GlideProfiles
import org.fcitx.fcitx5.android.input.glide.GlideRecordStore
import org.fcitx.fcitx5.android.input.glide.GlideRecordStore.Selection
import org.fcitx.fcitx5.android.input.glide.RimeScheme
import org.fcitx.fcitx5.android.input.glide.RimeSchemeReader
import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.importErrorDialog
import org.fcitx.fcitx5.android.utils.iso8601UTCDateTime
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.setup
import org.fcitx.fcitx5.android.utils.toast
import java.io.File

class GlideTypingSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().glide) {

    private lateinit var schemePreference: Preference
    private lateinit var grammarPreference: Preference
    private lateinit var resetPreference: Preference
    private lateinit var recordsPreference: Preference
    private lateinit var exportLauncher: ActivityResultLauncher<String>
    private lateinit var importLauncher: ActivityResultLauncher<String>

    /** what was chosen before the file */
    private var exported = Selection.All

    private val prefs = AppPrefs.getInstance().glide

    private val schemeReader by lazy {
        RimeSchemeReader(File(requireContext().getExternalFilesDir(null), RimeSchemeReader.RIME_DIR))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        exportLauncher = registerForActivityResult(CreateDocument("application/x-ndjson")) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = requireContext()
            lifecycleScope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openOutputStream(uri)!!.use { GlideRecordStore.export(ctx, exported, it) }
                    }
                }.let { ctx.toast(it) }
            }
        }
        // there's no common type for these files, so that some file managers would hide them
        importLauncher = registerForActivityResult(GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = requireContext()
            lifecycleScope.launch {
                try {
                    val count = withContext(Dispatchers.IO) {
                        ctx.contentResolver.openInputStream(uri)!!.use { GlideRecordStore.import(ctx, it) }
                    }
                    ctx.toast(getString(R.string.glide_records_imported, count))
                    updateCount()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ctx.importErrorDialog(R.string.glide_records_import_error)
                }
            }
        }
        savedInstanceState?.getInt(EXPORTED)?.let { exported = Selection.entries[it] }
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(EXPORTED, exported.ordinal)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)
        // it's looked up by key immediately, which throws unless the screen has been set
        resetPreference.dependency = prefs.enabled.key
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        // right below the switch. These stay available when recording is off, as long as there are some
        recordsPreference = Preference(screen.context).apply {
            setup(getString(R.string.glide_records)) { navigateWithAnim(SettingsRoute.GlideRecords) }
        }
        screen.addPreference(recordsPreference)
        screen.addPreference(Preference(screen.context).apply {
            setup(
                getString(R.string.glide_records_export),
                summary = getString(R.string.glide_records_export_summary)
            ) { chooseExport() }
        })
        screen.addPreference(Preference(screen.context).apply {
            setup(
                getString(R.string.glide_records_import),
                summary = getString(R.string.glide_records_import_summary)
            ) { importLauncher.launch("*/*") }
        })
        screen.addPreference(Preference(screen.context).apply {
            setup(getString(R.string.glide_records_clear)) { confirmClear() }
        })
        schemePreference = Preference(screen.context).apply {
            setup(
                getString(R.string.glide_scheme),
                summary = getString(R.string.glide_scheme_checking)
            )
            isSelectable = false
        }
        screen.addPreference(schemePreference)
        grammarPreference = Preference(screen.context).apply {
            setup(
                getString(R.string.glide_grammar),
                summary = getString(R.string.glide_scheme_checking)
            )
            isSelectable = false
        }
        screen.addPreference(grammarPreference)
        resetPreference = Preference(screen.context).apply {
            setup(getString(R.string.glide_adapt_reset)) { confirmReset() }
        }
        screen.addPreference(resetPreference)
        screen.addPreference(Preference(screen.context).apply {
            setup(
                getString(R.string.glide_about),
                summary = getString(R.string.glide_about_summary)
            )
            isSelectable = false
        })
    }

    private fun confirmReset() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.glide_adapt_reset)
            .setMessage(R.string.glide_adapt_reset_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.reset) { _, _ ->
                lifecycleScope.launch {
                    GlideProfiles.reset(requireContext())
                    updateCount()
                }
            }
            .show()
    }

    private fun choose(title: Int, selections: List<Selection>, onChosen: (Selection) -> Unit) {
        lifecycleScope.launch {
            val counts = GlideRecordStore.count(requireContext())
            val texts = selections.map {
                when (it) {
                    Selection.All -> getString(R.string.glide_records_all, counts.normal + counts.oneHanded)
                    Selection.Normal -> getString(R.string.glide_records_normal, counts.normal)
                    Selection.OneHanded -> getString(R.string.glide_records_one_handed, counts.oneHanded)
                    Selection.Annotated -> getString(R.string.glide_records_annotated, counts.annotated)
                }
            }
            AlertDialog.Builder(requireContext())
                .setTitle(title)
                .setItems(texts.toTypedArray()) { _, i -> onChosen(selections[i]) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun chooseExport() = choose(R.string.glide_records_export, Selection.entries) {
        exported = it
        val name = when (it) {
            Selection.All -> "all"
            Selection.Normal -> "normal"
            Selection.OneHanded -> "one-handed"
            Selection.Annotated -> "annotated"
        }
        exportLauncher.launch("glide-records-$name-${iso8601UTCDateTime()}.jsonl")
    }

    private fun confirmClear() = choose(
        R.string.glide_records_clear, listOf(Selection.All, Selection.Normal, Selection.OneHanded)
    ) { selection ->
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.glide_records_clear)
            .setMessage(R.string.glide_records_clear_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.clear) { _, _ ->
                lifecycleScope.launch {
                    GlideRecordStore.clear(requireContext(), selection)
                    updateCount()
                }
            }
            .show()
    }

    private suspend fun updateCount() {
        recordsPreference.summary = GlideRecordStore.count(requireContext()).run {
            getString(R.string.glide_records_count, normal, oneHanded, annotated)
        }
        resetPreference.summary =
            getString(R.string.glide_adapt_count, GlideProfiles.count(requireContext()))
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            updateCount()
            val (scheme, grammar) = withContext(Dispatchers.IO) { schemeReader.read() }
            val grammarUsable = withContext(Dispatchers.IO) {
                grammar != null && GlideEngineHolder.openGrammar(grammar) != null
            }
            schemePreference.setSummary(
                when (scheme) {
                    RimeScheme.Unknown -> R.string.glide_scheme_unknown
                    RimeScheme.Other -> R.string.glide_scheme_other
                    is RimeScheme.Flypy -> when (scheme.aux) {
                        GlideAux.Direct -> R.string.glide_scheme_flypy_direct
                        GlideAux.Slash -> R.string.glide_scheme_flypy_slash
                        GlideAux.Off -> R.string.glide_scheme_flypy
                    }
                }
            )
            grammarPreference.summary = when {
                grammar == null -> getString(
                    R.string.glide_grammar_missing,
                    "${RimeSchemeReader.DEFAULT_GRAMMAR}.gram"
                )
                grammarUsable -> getString(R.string.glide_grammar_found, grammar.name)
                else -> getString(R.string.glide_grammar_invalid, grammar.name)
            }
        }
    }

    companion object {
        private const val EXPORTED = "exported"
    }
}
