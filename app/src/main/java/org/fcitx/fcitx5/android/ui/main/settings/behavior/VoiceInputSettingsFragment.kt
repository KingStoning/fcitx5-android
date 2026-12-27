/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.WindowManager
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.voice.VoiceCredentialStore
import org.fcitx.fcitx5.android.data.voice.VoiceCredentials
import org.fcitx.fcitx5.android.input.keyboard.SpaceLongPressBehavior
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.setup
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent

class VoiceInputSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().voice) {

    private val spaceBehavior = AppPrefs.getInstance().keyboard.spaceKeyLongPressBehavior

    private val store by lazy { VoiceCredentialStore(requireContext().applicationContext) }

    private var credentials = VoiceCredentials()

    private lateinit var permissionLauncher: ActivityResultLauncher<String>

    private lateinit var holdSpacePreference: SwitchPreference
    private lateinit var permissionPreference: Preference
    private lateinit var apiKeyPreference: Preference
    private lateinit var appIdPreference: Preference
    private lateinit var accessTokenPreference: Preference

    private val permissionGranted
        get() = ContextCompat.checkSelfPermission(
            requireContext(), Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                updateState()
                // system won't show the dialog again after being denied twice
                if (!granted &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                ) {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", requireContext().packageName, null)
                        )
                    )
                }
            }
        lifecycleScope.launch {
            credentials = withContext(Dispatchers.IO) { store.load() }
            updateState()
        }
    }

    override fun onResume() {
        super.onResume()
        updateState()
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = requireContext()
        holdSpacePreference = SwitchPreference(ctx).apply {
            isPersistent = false
            isIconSpaceReserved = false
            isSingleLineTitle = false
            setTitle(R.string.voice_hold_space)
            setSummary(R.string.voice_hold_space_summary)
            setOnPreferenceChangeListener { _, enable ->
                if (enable as Boolean) {
                    showPrivacyDialog(confirm = true)
                } else {
                    spaceBehavior.setValue(SpaceLongPressBehavior.None)
                    updateState()
                }
                // state would be changed after confirmation
                false
            }
        }
        permissionPreference = Preference(ctx).apply {
            setup(ctx.getString(R.string.voice_mic_permission)) {
                if (!permissionGranted) {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
        apiKeyPreference = secretPreference(
            R.string.voice_api_key, { it.apiKey }, { c, v -> c.copy(apiKey = v) }
        )
        appIdPreference = secretPreference(
            R.string.voice_app_id, { it.appId }, { c, v -> c.copy(appId = v) }
        )
        accessTokenPreference = secretPreference(
            R.string.voice_access_token, { it.accessToken }, { c, v -> c.copy(accessToken = v) }
        )
        // put those before recognition options
        holdSpacePreference.order = -3
        permissionPreference.order = -2
        screen.addPreference(holdSpacePreference)
        screen.addPreference(permissionPreference)
        screen.addCategory(R.string.voice_credentials) {
            isIconSpaceReserved = false
            addPreference(apiKeyPreference)
            addPreference(appIdPreference)
            addPreference(accessTokenPreference)
        }
        screen.addPreference(Preference(ctx).apply {
            setup(ctx.getString(R.string.voice_privacy)) { showPrivacyDialog(confirm = false) }
        })
    }

    private fun updateState() {
        holdSpacePreference.isChecked =
            spaceBehavior.getValue() == SpaceLongPressBehavior.VoiceInput
        permissionPreference.setSummary(
            if (permissionGranted) R.string.voice_mic_granted else R.string.voice_mic_denied
        )
        listOf(
            apiKeyPreference to credentials.apiKey,
            appIdPreference to credentials.appId,
            accessTokenPreference to credentials.accessToken
        ).forEach { (preference, value) ->
            preference.setSummary(
                if (value.isEmpty()) R.string.voice_key_not_set else R.string.voice_key_set
            )
        }
    }

    private fun showPrivacyDialog(confirm: Boolean) {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.voice_privacy)
            .setMessage(R.string.voice_privacy_message)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (!confirm) return@setPositiveButton
                spaceBehavior.setValue(SpaceLongPressBehavior.VoiceInput)
                updateState()
                if (!permissionGranted) {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
            .apply { if (confirm) setNegativeButton(android.R.string.cancel, null) }
            .show()
    }

    private fun secretPreference(
        @StringRes title: Int,
        get: (VoiceCredentials) -> String,
        set: (VoiceCredentials, String) -> VoiceCredentials
    ) = Preference(requireContext()).apply {
        setup(context.getString(title)) { editSecret(title, get, set) }
    }

    private fun editSecret(
        @StringRes title: Int,
        get: (VoiceCredentials) -> String,
        set: (VoiceCredentials, String) -> VoiceCredentials
    ) {
        val ctx = requireContext()
        val editText = AppCompatEditText(ctx).apply {
            // password type also prevents input methods from learning it
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            // never show the saved one
            setHint(if (get(credentials).isEmpty()) R.string.voice_key_not_set else R.string.voice_key_set)
            // do not save the text into instance state
            isSaveEnabled = false
        }
        val content = ctx.frameLayout {
            add(editText, lParams(matchParent) {
                marginStart = dp(20)
                marginEnd = dp(20)
            })
        }
        AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(content)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val value = editText.text?.toString().orEmpty().trim()
                if (value.isNotEmpty()) save(value) { set(it, value) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .apply {
                if (get(credentials).isNotEmpty()) {
                    setNeutralButton(R.string.delete) { _, _ -> save("") { set(it, "") } }
                }
            }
            .show()
            // no screenshot
            .window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun save(value: String, transform: (VoiceCredentials) -> VoiceCredentials) {
        val ctx = requireContext()
        if (!VoiceCredentials.isValidValue(value)) {
            ctx.toast(R.string.voice_key_invalid)
            return
        }
        val updated = transform(credentials)
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { store.save(updated) }.isSuccess
            }
            if (saved) {
                credentials = updated
                // it's most likely copied from browser, don't leave it in clipboard history
                if (value.isNotEmpty()) ClipboardManager.forget(value)
            } else {
                ctx.toast(R.string.voice_key_save_failed)
            }
            updateState()
        }
    }
}
