/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.input.glide.GlideEngineHolder
import org.fcitx.fcitx5.android.input.glide.GlideProfiles
import org.fcitx.fcitx5.android.input.glide.GlideRecordStore
import org.fcitx.fcitx5.android.input.glide.RimeScheme
import org.fcitx.fcitx5.android.input.glide.RimeSchemeReader
import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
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
                        ctx.contentResolver.openOutputStream(uri)!!.use { GlideRecordStore.export(ctx, it) }
                    }
                }.let { ctx.toast(it) }
            }
        }
        super.onCreate(savedInstanceState)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)
        // it's looked up by key immediately, which throws unless the screen has been set
        resetPreference.dependency = prefs.enabled.key
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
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
        // these stay available when recording is off, as long as there are some
        recordsPreference = Preference(screen.context).apply {
            setup(getString(R.string.glide_records)) { navigateWithAnim(SettingsRoute.GlideRecords) }
        }
        screen.addPreference(recordsPreference)
        screen.addPreference(Preference(screen.context).apply {
            setup(
                getString(R.string.glide_records_export),
                summary = getString(R.string.glide_records_export_summary)
            ) { exportLauncher.launch("glide-records-${iso8601UTCDateTime()}.jsonl") }
        })
        screen.addPreference(Preference(screen.context).apply {
            setup(getString(R.string.glide_records_clear)) { confirmClear() }
        })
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

    private fun confirmClear() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.glide_records_clear)
            .setMessage(R.string.glide_records_clear_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.clear) { _, _ ->
                lifecycleScope.launch {
                    GlideRecordStore.clear(requireContext())
                    updateCount()
                }
            }
            .show()
    }

    private suspend fun updateCount() {
        recordsPreference.summary =
            getString(R.string.glide_records_count, GlideRecordStore.count(requireContext()))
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
}
