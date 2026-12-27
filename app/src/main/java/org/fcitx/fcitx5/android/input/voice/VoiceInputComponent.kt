/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.Manifest
import android.content.pm.PackageManager
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.voice.VoiceCredentialStore
import org.fcitx.fcitx5.android.data.voice.VoiceException
import org.fcitx.fcitx5.android.data.voice.VoiceRecognitionMode
import org.fcitx.fcitx5.android.data.voice.VoiceRecorder
import org.fcitx.fcitx5.android.data.voice.VolcProtocol
import org.fcitx.fcitx5.android.data.voice.VolcRealtimeProtocol
import org.fcitx.fcitx5.android.data.voice.VolcRecognizer
import org.fcitx.fcitx5.android.data.voice.VolcSentenceProtocol
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.broadcast.PreeditEmptyStateComponent
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView.HoldListener
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView.HoldResult
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.voice.VoiceInputPolicy.Decision
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.toast
import org.mechdancer.dependency.manager.must
import timber.log.Timber

/**
 * Press and hold space key to talk, release to finish. Release on the cancel button, or tap it, to
 * cancel. Nothing else that a finger does by accident cancels.
 *
 * Microphone is only used while the key is being held.
 */
class VoiceInputComponent : UniqueViewComponent<VoiceInputComponent, View>(),
    InputBroadcastReceiver {

    private val context by manager.context()
    private val theme by manager.theme()
    private val service by manager.inputMethodService()
    private val preeditState: PreeditEmptyStateComponent by manager.must()
    private val commonKeyActionListener: CommonKeyActionListener by manager.must()

    private val spaceKeyLongPressBehavior by AppPrefs.getInstance().keyboard.spaceKeyLongPressBehavior
    private val voicePrefs = AppPrefs.getInstance().voice

    // credentials are not available before first unlock
    private val credentialStore by lazy {
        if (FcitxApplication.getInstance().isDirectBootMode) null
        else VoiceCredentialStore(service.applicationContext)
    }

    private val ui by lazy {
        VoiceInputUi(context, theme).apply {
            // another finger may tap it while recording, too
            cancelButton.setOnClickListener { cancel() }
        }
    }

    override val view: View get() = ui.root

    /** @param width of the keyboard in one-handed mode, null otherwise */
    fun setOneHandedPadding(left: Int, right: Int, width: Int?) =
        ui.setOneHandedPadding(left, right, width)

    private var isPassword = false

    private var sessionJob: Job? = null

    /** not null only when recording */
    private var recorder: VoiceRecorder? = null

    /** finger that holds the space key is on the cancel button */
    private var willCancel = false

    val holdListener = object : HoldListener {
        override fun onHoldStart(): HoldResult {
            // previous session is not finished
            if (sessionJob != null) return HoldResult.Handled
            val decision = VoiceInputPolicy.decide(
                spaceKeyLongPressBehavior,
                composing = !preeditState.isEmpty,
                password = isPassword,
                configured = credentialStore?.exists() == true,
                permissionGranted = ContextCompat.checkSelfPermission(
                    service, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
            )
            return when (decision) {
                Decision.NotEnabled -> HoldResult.Ignored
                Decision.Composing -> HoldResult.Rejected
                Decision.Password -> {
                    service.toast(R.string.voice_disabled_in_password)
                    HoldResult.Handled
                }
                Decision.NotConfigured -> {
                    openSettings(R.string.voice_not_configured)
                    HoldResult.Handled
                }
                Decision.NoPermission -> {
                    openSettings(R.string.voice_no_permission)
                    HoldResult.Handled
                }
                Decision.Start -> {
                    start()
                    HoldResult.Started
                }
            }
        }

        override fun onHoldMove(view: View, x: Float, y: Float) {
            // still possible after max duration was exceeded
            if (sessionJob == null) return
            val cancel = ui.isOnCancelButton(view, x, y)
            if (cancel == willCancel) return
            willCancel = cancel
            InputFeedbacks.hapticFeedback(view, longPress = true)
            if (recorder != null) ui.showRecording(willCancel) else ui.showRecognizing(willCancel)
        }

        override fun onHoldEnd(cancelled: Boolean) {
            when {
                willCancel -> cancel()
                recorder == null -> {}
                cancelled -> cancel()
                else -> finish()
            }
        }
    }

    private fun openSettings(reason: Int) {
        service.toast(reason)
        // storage of settings is not available before first unlock
        if (credentialStore != null) {
            AppUtil.launchMainToVoiceInput(service)
        }
    }

    private fun start() {
        val recorder = VoiceRecorder().also { this.recorder = it }
        willCancel = false
        ui.setText("")
        ui.showRecording(willCancel = false)
        // start lazily to make sure sessionJob is set before it runs
        val job = service.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            var text = ""
            try {
                text = runSession(recorder)
                if (text.isBlank()) service.toast(R.string.voice_no_speech)
            } catch (e: CancellationException) {
                // reset if it's not cancelled by cancel()
                if (sessionJob === coroutineContext.job) reset()
                throw e
            } catch (e: VoiceException) {
                // do not discard what user has said
                text = e.partialText
                showError(e)
            } catch (e: Exception) {
                // message may contain request details, only log the type
                Timber.w("Voice input failed: ${e.javaClass.name}")
                service.toast(R.string.voice_error_network)
            }
            // no suspension point here, so it's still the same editor when recording started
            reset()
            text = VoiceResultText.removeTrailingFullStop(text)
            if (text.isNotBlank()) {
                commonKeyActionListener.listener.onKeyAction(
                    KeyAction.CommitAction(text), KeyActionListener.Source.Keyboard
                )
            }
        }
        sessionJob = job
        job.start()
    }

    private suspend fun runSession(recorder: VoiceRecorder): String = coroutineScope {
        val audio = Channel<ByteArray>(Channel.UNLIMITED)
        val recording = async {
            val duration = recorder.record(audio) { level ->
                ui.root.post { if (this@VoiceInputComponent.recorder != null) ui.setLevel(level) }
            }
            // released, or max duration exceeded
            if (this@VoiceInputComponent.recorder === recorder) {
                if (willCancel) cancel() else finish()
            }
            duration
        }
        val mode = voicePrefs.mode.getValue()
        val credentials = withContext(Dispatchers.IO) { credentialStore?.load() }
        if (credentials == null || !credentials.isUsableFor(mode)) {
            recording.cancel()
            openSettings(
                if (credentials?.hasLegacyKey == true) R.string.voice_realtime_requires_api_key
                else R.string.voice_not_configured
            )
            throw CancellationException()
        }
        val protocol: VolcProtocol = when (mode) {
            VoiceRecognitionMode.Sentence -> VolcSentenceProtocol(
                voicePrefs.sentenceModel.getValue().resourceId,
                voicePrefs.removeDisfluency.getValue()
            )
            VoiceRecognitionMode.Realtime -> VolcRealtimeProtocol()
        }
        VolcRecognizer().recognize(protocol, credentials, audio) { ui.setText(it) }
    }

    private fun showError(e: VoiceException) {
        val message = service.getString(
            when (e.reason) {
                VoiceException.Reason.Microphone -> R.string.voice_error_microphone
                VoiceException.Reason.Network -> R.string.voice_error_network
                VoiceException.Reason.Timeout -> R.string.voice_error_timeout
                VoiceException.Reason.Unauthorized -> R.string.voice_error_unauthorized
                VoiceException.Reason.Server -> R.string.voice_error_server
            }
        )
        service.toast(if (e.detail.isEmpty()) message else "$message\n${e.detail}")
    }

    private fun finish() {
        recorder?.stop()
        recorder = null
        ui.showRecognizing(willCancel)
    }

    private fun reset() {
        recorder?.stop()
        recorder = null
        sessionJob = null
        willCancel = false
        ui.hide()
    }

    /**
     * Stop recording and drop connection immediately, result would be discarded.
     */
    fun cancel() {
        val job = sessionJob ?: return
        reset()
        job.cancel()
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        // result must not go to another editor
        cancel()
        isPassword = VoiceInputPolicy.isPassword(info.inputType)
    }
}
