/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import android.content.res.Configuration
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.inputmethod.EditorInfo
import androidx.annotation.Keep
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.glide.decoder.GlideAux
import org.fcitx.fcitx5.android.input.glide.decoder.GlideContext
import org.fcitx.fcitx5.android.input.glide.decoder.GlideDecoder
import org.fcitx.fcitx5.android.input.glide.decoder.GlideLayout
import org.fcitx.fcitx5.android.input.glide.decoder.GlidePath
import org.fcitx.fcitx5.android.input.glide.decoder.GlideResult
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.onehanded.OneHandedComponent
import org.fcitx.fcitx5.android.input.popup.PopupComponent
import org.fcitx.fcitx5.android.input.voice.VoiceInputPolicy
import org.mechdancer.dependency.manager.must
import splitties.bitflags.hasFlag
import java.io.File

/**
 * Turns glides on the keyboard into keys for Rime. Never logs or stores what has been typed, unless the user has turned
 * on [GlideRecordStore].
 */
class GlideTypingComponent : UniqueViewComponent<GlideTypingComponent, View>(),
    InputBroadcastReceiver, GlideListener {

    private val context by manager.context()
    private val theme by manager.theme()
    private val service by manager.inputMethodService()
    private val fcitx by manager.fcitx()
    private val popup: PopupComponent by manager.must()
    private val oneHanded: OneHandedComponent by manager.must()

    private val prefs = AppPrefs.getInstance().glide
    private val showTrail by prefs.showTrail
    private val showPreview by prefs.showPreview
    private val recognizeAux by prefs.recognizeAux
    private val rightThumb by prefs.rightThumb
    private val adaptToUser by prefs.adaptToUser
    private val record by prefs.record

    private var enabled = prefs.enabled.getValue()

    @Keep
    private val onEnabledChangeListener = ManagedPreference.OnChangeListener<Boolean> { _, v ->
        enabled = v
        if (v) {
            updateAvailability()
        } else {
            reset()
            service.postFcitxJob {
                observer.discard()
                recorder.discard()
            }
            committedText = ""
            setupJob?.cancel()
            engine = null
            GlideEngineHolder.release()
        }
    }

    private var ime: InputMethodEntry? = null
    private var password = false

    /** app doesn't want that anything is learned from this input field */
    @Volatile
    private var incognito = false
    private var engine: GlideDecoder? = null
    private var setupJob: Job? = null

    /** keyboard supports glide typing for current input method and input field */
    private val usable get() = enabled && !password && ime?.let(::isRimeComposing) ?: false

    private val schemeReader by lazy {
        RimeSchemeReader(File(context.getExternalFilesDir(null), RimeSchemeReader.RIME_DIR))
    }

    @Volatile
    private var schemeAux = GlideAux.Direct
    private val aux get() = if (recognizeAux) schemeAux else GlideAux.Off

    /**
     * End of the text that has just been committed in this input field, for guessing what
     * may follow. Empty if the cursor could have been moved since then.
     */
    @Volatile
    private var committedText = ""
    private var committedCursor = -1

    /** only accessed in fcitx jobs, which never run in parallel */
    private val composition = GlideComposition()

    /** same here */
    private val observer = GlideObserver {
        if (adaptToUser) GlideProfiles.learn(context, it, remember = !incognito)
    }

    /** same here */
    private val recorder = GlideRecorder { if (record) GlideRecordStore.append(context, it) }

    /** what a glide would be decoded with, unless the composition changes */
    @Volatile
    private var latestContext = GlideContext()

    /** incremented with everything that makes results of previous glides obsolete */
    private var actionCount = 0

    /** [actionCount] of the glide that can still be undone */
    private var undoable = -1

    // current glide
    private var glideId = 0
    private var gliding = false
    private var layout: GlideLayout? = null
    private var glideContext = GlideContext()
    private var fingerX = 0f
    private var fingerY = 0f
    private var previewJob: Job? = null
    private var latePreviewJob: Job? = null
    private var lastPreviewTime = 0L

    /** where the trail is drawn, coordinates of glides are relative to it */
    private var container: ViewGroup? = null
    private val containerLocation = intArrayOf(0, 0)
    private var trail: GlideTrailView? = null
    private var preview: GlidePreviewUi? = null

    // alternatives of the last glide, together with the text of preedit they belong to
    private var last: GlideResult? = null
    private var alternatives: List<GlideResult> = emptyList()
    private var preeditText = ""

    private val alternativesUi by lazy {
        GlideAlternativesUi(context, theme).apply { onSelect = ::selectAlternative }
    }

    override val view get() = alternativesUi.root

    init {
        prefs.enabled.registerOnChangeListener(onEnabledChangeListener)
    }

    private fun isRimeComposing(ime: InputMethodEntry) =
        ime.uniqueName == RIME && ime.subMode.icon in RIME_CHINESE_ICONS

    private fun updateAvailability() {
        if (!usable) return
        val schema = ime?.subMode?.name
        setupJob?.cancel()
        setupJob = service.lifecycleScope.launch {
            val setup = withContext(Dispatchers.IO) { schemeReader.read(schema) }
            schemeAux = when (val s = setup.scheme) {
                is RimeScheme.Flypy -> s.aux
                RimeScheme.Other -> GlideAux.Off
                RimeScheme.Unknown -> GlideAux.Direct
            }
            // the same one again if nothing has changed
            engine = GlideEngineHolder.get(service.applicationContext, setup.grammar)
        }
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        reset()
        committedText = ""
        committedCursor = -1
        password = VoiceInputPolicy.isPassword(info.inputType) || capFlags.has(CapabilityFlag.Password)
        incognito = info.imeOptions.hasFlag(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        updateAvailability()
    }

    override fun onImeUpdate(ime: InputMethodEntry) {
        val changed = this.ime != ime
        this.ime = ime
        if (changed) invalidateResults()
        // Unconditionally re-check build/*.schema.yaml timestamps so in-place Rime deployments
        // (e.g. `/flypy` or `wanxiang_pro` option switches with the same display name) apply immediately.
        updateAvailability()
    }

    override fun onClientPreeditUpdate(data: FormattedText) = checkPreedit()

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) = checkPreedit()

    /** composition may be changed by selecting candidates, physical keyboard, or the app */
    private fun checkPreedit() {
        if (last != null && fcitx.runImmediately { preeditText() } != preeditText) hideAlternatives()
    }

    private fun FcitxAPI.preeditText() =
        (inputPanelCached.preedit.strings + clientPreeditCached.strings).joinToString("")

    private fun FormattedText.upToCursor(): String {
        val s = toString()
        return if (cursor in 0..s.length) s.substring(0, cursor) else s
    }

    private fun FcitxAPI.activePreeditUpToCursor(): String {
        val panel = inputPanelCached.preedit
        return if (panel.isNotEmpty()) panel.upToCursor() else clientPreeditCached.upToCursor()
    }

    fun onCommitText(text: String) {
        if (!usable) return
        committedText = (committedText + text).takeLast(MAX_PREVIOUS_TEXT)
        committedCursor = -1
        service.postFcitxJob {
            val signature = signature()
            observer.onCommit(text, signature)
            recorder.onCommit(text, signature)
        }
    }

    override fun onSelectionUpdate(start: Int, end: Int) {
        if (committedText.isEmpty()) return
        // first update after commit tells where the cursor belongs
        if (committedCursor == -1 && start == end) committedCursor = start
        else if (start != end || start != committedCursor) committedText = ""
    }

    private fun invalidateResults() {
        actionCount++
        hideAlternatives()
    }

    /** drop everything that belongs to the current input field */
    fun reset() {
        invalidateResults()
        if (gliding) onGlideCancel()
        trail?.clear()
        if (enabled) service.postFcitxJob {
            observer.discard()
            recorder.onReset()
        }
    }

    fun attachKeyboard(container: ViewGroup) {
        this.container = container
    }

    // region glide

    override fun isGlideAvailable() = engine != null && usable

    override fun onGlideStart(points: GlidePoints, layout: GlideLayout) {
        glideId++
        glideContext = if (fcitx.runImmediately { preeditText() }.isEmpty()) {
            GlideContext(aux, previousText = freshPreviousText()).also { latestContext = it }
        } else latestContext
        gliding = true
        this.layout = layout
        invalidateResults()
        lastPreviewTime = 0L
        fingerX = points.lastX
        fingerY = points.lastY
        if (showTrail) {
            trailView()?.run {
                begin()
                points.forEach(::add)
            }
        }
    }

    private fun trailView(): GlideTrailView? {
        val container = container ?: return null
        val view = trail ?: GlideTrailView(context, theme).also { trail = it }
        if (view.parent !== container) {
            (view.parent as? ViewGroup)?.removeView(view)
            container.addView(view, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        return view
    }

    override fun onGlideMove(x: Float, y: Float) {
        if (!gliding) return
        fingerX = x
        fingerY = y
        if (showTrail) trail?.add(x, y)
    }

    override fun onGlideUpdate(points: GlidePoints) {
        if (!gliding || !showPreview) return
        val (x, y) = fingerInWindow()
        preview?.move(x, y)
        val engine = engine ?: return
        val layout = layout ?: return
        val now = SystemClock.uptimeMillis()
        if (previewJob?.isActive == true || now - lastPreviewTime < PREVIEW_INTERVAL) {
            updatePreviewLater(points)
            return
        }
        lastPreviewTime = now
        val id = glideId
        val path = points.toPathAt(now)
        val glideContext = glideContext
        val grip = grip()
        previewJob = service.lifecycleScope.launch {
            val result = engine.decode(path, layout, glideContext, grip, 1).firstOrNull()
                ?: return@launch
            if (!gliding || id != glideId || result.text.isEmpty()) return@launch
            showPreview(result.text)
        }
        if (now - points.lastTime < MAX_DWELL_PREVIEW_MS) {
            updatePreviewLater(points)
        }
    }

    /** There are no events while the finger rests, but people look at the preview then */
    private fun updatePreviewLater(points: GlidePoints) {
        if (latePreviewJob?.isActive == true) return
        val id = glideId
        latePreviewJob = service.lifecycleScope.launch {
            delay(PREVIEW_INTERVAL)
            latePreviewJob = null
            if (gliding && id == glideId) onGlideUpdate(points)
        }
    }

    private fun grip(): GlideGrip {
        // both hands are needed to hold it this way
        val landscape =
            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val container = container
        val isOneHanded = oneHanded.isActive
        if ((!rightThumb && !isOneHanded) || landscape || container == null) return GlideGrip(landscape)
        // nobody moves the keyboard to the left for the right thumb
        return GlideGrip.ofThumb(
            container,
            leftHand = isOneHanded && oneHanded.isLeft,
            oneHanded = isOneHanded
        )
    }

    private suspend fun GlideDecoder.decode(
        path: GlidePath,
        layout: GlideLayout,
        glideContext: GlideContext,
        grip: GlideGrip,
        maxResults: Int
    ) = withContext(GlideEngineHolder.dispatcher) {
        profile = if (adaptToUser) GlideProfiles.get(context, grip) else null
        thumb = grip.thumb
        recentWords = GlideProfiles.recentWords.also { if (!adaptToUser) it.clear() }
        decode(path, layout, glideContext, maxResults)
    }

    private fun fingerInWindow(): Pair<Float, Float> {
        container?.getLocationInWindow(containerLocation)
        return Pair(containerLocation[0] + fingerX, containerLocation[1] + fingerY)
    }

    private fun showPreview(text: String) {
        val ui = preview ?: GlidePreviewUi(context, theme, popup.root).also { preview = it }
        val (x, y) = fingerInWindow()
        ui.show(text, x, y)
    }

    private fun endFeedback() {
        gliding = false
        layout = null
        previewJob?.cancel()
        latePreviewJob?.cancel()
        preview?.hide()
    }

    override fun onGlideCancel() {
        endFeedback()
        trail?.clear()
    }

    override fun onGlideEnd(path: GlidePath, layout: GlideLayout) {
        // input field has changed in the meantime
        if (!gliding) return
        endFeedback()
        val engine = engine ?: return
        val action = ++actionCount
        undoable = action
        val grip = grip()
        // must not be asked later, the next input field may be another one
        val recording = record && !incognito
        val time = System.currentTimeMillis()
        service.postFcitxJob {
            val before = signature()
            composition.forgetGlide()
            val glideContext = composition.context(before, aux, previousText(before))
            val results = engine.decode(
                path, layout, glideContext, grip, GlideAlternatives.RESULTS
            )
            val draft = if (recording) {
                GlideRecord.of(time, path, layout, grip, glideContext, results)
            } else {
                // whatever is entered from now on has nothing to do with the glides before
                recorder.onReset()
                null
            }
            val primary = results.firstOrNull()
            if (primary == null) {
                draft?.let(recorder::onFailure)
                return@postFcitxJob
            }
            val fallback = if (primary.keys.any { it in 'A'..'Z' }) {
                results.firstOrNull { r -> r.keys.none { it in 'A'..'Z' } }
            } else null
            val outcome = replaceWithFallback(before, "", primary, fallback)
            if (outcome == null) {
                draft?.let(recorder::onFailure)
                return@postFcitxJob
            }
            val (best, after) = outcome
            composition.onGlide(before, best, after)
            observer.onGlide(
                GlideObservation(
                    path, layout, grip, best.keys, confirmed = false, best.probability,
                    auxEnabled = glideContext.aux != GlideAux.Off
                ),
                after
            )
            onCompositionUpdate(after)
            val ordered = if (best === results[0]) {
                results
            } else {
                listOf(best) + results.filter { it !== best && it !== results[0] }
            }
            val others = GlideAlternatives.choose(ordered, GlideAlternativesUi.MAX_COUNT)
            val entry = draft?.let {
                recorder.onGlide(
                    it.copy(entered = best.keys, offered = others.map(results::indexOf)), after
                )
            }
            offerAlternatives(action, best, others) { entry?.visible = it }
        }
    }

    // endregion

    // region output

    private suspend fun FcitxAPI.signature() = replaceComposition(null, 0, "").orEmpty()

    /**
     * Replaces [erasedKeys] at the end of composition [expected] with [primary] (or [fallback] if
     * [primary] is rejected). If [erasedKeys] were already erased before [primary] failed mid-way,
     * restores [erasedKeys] so Rime's preedit is never left half-deleted.
     */
    private suspend fun FcitxAPI.replaceWithFallback(
        expected: String,
        erasedKeys: String,
        primary: GlideResult,
        fallback: GlideResult? = null,
        onRestored: (suspend (String) -> Unit)? = null
    ): Pair<GlideResult, String>? {
        if (erasedKeys.isNotEmpty() && signature() != expected) return null
        replaceComposition(expected, erasedKeys.length, primary.keys)?.let {
            return primary to it
        }
        var current = signature()
        if (fallback != null) {
            val eraseForFallback = if (current == expected) erasedKeys.length else 0
            replaceComposition(current, eraseForFallback, fallback.keys)?.let {
                return fallback to it
            }
            current = signature()
        }
        if (erasedKeys.isNotEmpty() && current != expected) {
            replaceComposition(current, 0, erasedKeys)?.let { restored ->
                onRestored?.invoke(restored)
            }
        }
        return null
    }

    private suspend fun FcitxAPI.onCompositionUpdate(signature: String) {
        latestContext = composition.context(signature, aux, previousText(signature))
    }

    private fun textBeforeCursor(): String = service.currentInputConnection
        ?.getTextBeforeCursor(MAX_PREVIOUS_TEXT, 0)
        ?.toString()
        .orEmpty()
        .takeLastWhile { !it.isWhitespace() && !it.isISOControl() }
        .takeLast(MAX_PREVIOUS_TEXT)

    /**
     * Refreshes surrounding text from the active [android.view.inputmethod.InputConnection] when
     * composition is empty so cursor movements, candidate commits, or app edits never leave stale
     * [committedText] for `.gram` scoring, while still preserving a just-committed string before
     * an async editor round-trips its first selection update.
     */
    private fun freshPreviousText(): String {
        val raw = service.currentInputConnection
            ?.getTextBeforeCursor(MAX_PREVIOUS_TEXT, 0)
            ?.toString()
            ?: return committedText
        val clean = raw
            .takeLastWhile { !it.isWhitespace() && !it.isISOControl() }
            .takeLast(MAX_PREVIOUS_TEXT)
        if (committedText.isNotEmpty() && committedCursor == -1 && !clean.endsWith(committedText)) {
            return committedText
        }
        committedText = clean
        return clean
    }

    /** what Rime currently makes of the composition, or the text before it */
    private suspend fun FcitxAPI.previousText(signature: String): String {
        if (signature.isEmpty()) return committedText.ifEmpty { textBeforeCursor() }
        val ctx = composition.context(signature, aux)
        // there's no telling what the pending letter will be
        val pending = ctx.pendingInitial != '\u0000'
        if (pending && ctx.previousSyllable.isEmpty()) {
            return committedText.ifEmpty { textBeforeCursor() }
        }
        val text = getCandidates(0, 1).firstOrNull()?.text.orEmpty()
        val base = if (pending && text.length > 1) text.dropLast(1) else text
        return base.takeLast(MAX_PREVIOUS_TEXT)
    }

    /**
     * Must be called for all actions from virtual keyboards
     * @return true if the action has been taken care of
     */
    fun onKeyAction(action: KeyAction): Boolean {
        if (!enabled) return false
        // BackSpace key sends this one before the actual BackSpace
        if (action is KeyAction.DeleteSelectionAction && action.totalCnt == 0) return false
        // Shift / CapsLock only changes keyboard state, not the composition or editor
        if (action is KeyAction.CapsAction) return false
        val undo = undoable == actionCount
        invalidateResults()
        // whatever is committed because of this key will be appended later
        val isCommitKey = action is KeyAction.SymAction && action.sym.sym in COMMIT_KEYS
        if (!isCommitKey && (action !is KeyAction.FcitxKeyAction || !action.act.isCompositionKey())) {
            committedText = ""
        }
        if (!isGlideAvailable()) return false
        when (action) {
            is KeyAction.SymAction -> {
                if (!undo || action.sym.sym != FcitxKeyMapping.FcitxKey_BackSpace) {
                    // probably a correction, or moving the cursor
                    if (action.sym.sym !in COMMIT_KEYS) service.postFcitxJob {
                        observer.discard()
                        recorder.onCorrect()
                    }
                    return false
                }
                service.postFcitxJob {
                    if (!undoGlide()) sendKey(action.sym, action.states)
                }
                return true
            }
            is KeyAction.FcitxKeyAction -> {
                if (!action.act.isCompositionKey()) return false
                val letter = action.act[0]
                service.postFcitxJob {
                    val before = signature()
                    if (letter == '/' && before.isEmpty()) committedText = ""
                    val preBefore = if (letter in 'a'..'z' && before.isNotEmpty()) {
                        activePreeditUpToCursor()
                    } else ""
                    sendKey(action.act, action.states.states, action.code)
                    val after = signature()
                    val (mergedAsAux, openedNewSyl) = if (letter in 'a'..'z' && before.isNotEmpty() && after.isNotEmpty()) {
                        classifyManualLetterInPreedit(preBefore, activePreeditUpToCursor(), aux, before, after)
                    } else {
                        false to false
                    }
                    composition.onLetter(
                        before = before,
                        letter = letter,
                        after = after,
                        mergedIntoPreviousSyllable = mergedAsAux,
                        openedNewSyllable = openedNewSyl
                    )
                    observer.onContinue()
                    recorder.onContinue()
                    onCompositionUpdate(after)
                }
                return true
            }
            else -> return false
        }
    }

    private fun String.isCompositionKey() =
        length == 1 && (this[0] in 'a'..'z' || this[0] in 'A'..'Z' || this[0] == '/')

    private suspend fun FcitxAPI.undoGlide(): Boolean {
        observer.discard()
        val glide = composition.lastGlide ?: return false
        composition.forgetGlide()
        val after = replaceComposition(glide.signature, glide.keys.length, "") ?: return false
        composition.onUndo(after)
        recorder.onUndo()
        if (adaptToUser && !incognito) GlideProfiles.reject(glide.keys)
        onCompositionUpdate(after)
        return true
    }

    private fun selectAlternative(index: Int) {
        val result = alternatives.getOrNull(index) ?: return
        val replaced = last ?: return
        val others = alternatives.toMutableList().also { it[index] = replaced }
        // don't hide them, they'll be back very soon
        val action = ++actionCount
        undoable = action
        service.postFcitxJob {
            val glide = composition.lastGlide ?: run {
                service.lifecycleScope.launch { hideAlternatives() }
                return@postFcitxJob
            }
            val outcome = replaceWithFallback(
                expected = glide.signature,
                erasedKeys = glide.keys,
                primary = result,
                onRestored = { restoredSig ->
                    composition.onReplace(replaced, restoredSig)
                    onCompositionUpdate(restoredSig)
                }
            )
            if (outcome == null) {
                service.lifecycleScope.launch { hideAlternatives() }
                return@postFcitxJob
            }
            val (chosen, after) = outcome
            composition.onReplace(chosen, after)
            // first, because it does not matter anymore as soon as the chosen one is accepted
            if (adaptToUser && !incognito) GlideProfiles.reject(replaced.keys)
            observer.onReplace(chosen.keys, chosen.probability, after)
            recorder.onPick(chosen.keys, after)
            onCompositionUpdate(after)
            offerAlternatives(action, chosen, others)
        }
    }

    private fun FcitxAPI.offerAlternatives(
        action: Int, best: GlideResult, others: List<GlideResult>, onShown: (Int) -> Unit = {}
    ) {
        val text = preeditText()
        service.lifecycleScope.launch {
            if (action != actionCount) return@launch
            if (others.isEmpty() || text.isEmpty()) {
                hideAlternatives()
                return@launch
            }
            last = best
            alternatives = others
            preeditText = text
            val barWidth = generateSequence(view.parent as? View) { it.parent as? View }
                .firstNotNullOfOrNull { it.width.takeIf { w -> w > 0 } }
                ?: context.resources.displayMetrics.widthPixels
            onShown(alternativesUi.show(others.map { it.text }, (barWidth * MAX_WIDTH_PERCENT).toInt()))
        }
    }

    private fun hideAlternatives() {
        if (last == null) return
        last = null
        alternatives = emptyList()
        alternativesUi.hide()
    }

    // endregion

    /** the input view won't be used any more */
    fun release() {
        prefs.enabled.unregisterOnChangeListener(onEnabledChangeListener)
        reset()
        setupJob?.cancel()
        preview?.detach()
        container = null
    }

    companion object {
        private const val RIME = "rime"

        /**
         * It's another one in ASCII mode and while deploying. While Rime is loading there's none
         * at all, glides won't have any result then, but they shouldn't enter symbols either.
         */
        private val RIME_CHINESE_ICONS = setOf("fcitx-rime", "")

        private const val MAX_PREVIOUS_TEXT = 8

        private val COMMIT_KEYS =
            setOf(FcitxKeyMapping.FcitxKey_space, FcitxKeyMapping.FcitxKey_Return)

        // milliseconds
        private const val PREVIEW_INTERVAL = 80L
        private const val MAX_DWELL_PREVIEW_MS = 450L

        private const val MAX_WIDTH_PERCENT = 0.55f

        private fun Char.isSyllableDelimiter(): Boolean = isWhitespace() || this == '\''

        /**
         * Inspects Rime's preedit before and after a manual lowercase letter key tap while composing
         * to determine whether Rime merged the letter into the preceding syllable (e.g. direct-aux
         * `"xt"` -> `"xtx"`, `"学"` -> `"学x"`, or `"xué"` -> `"xué"`) vs opening a new 1-letter
         * trailing syllable segment (`"xt"` -> `"xt x"`, `"学"` -> `"学 x"`, `"xt'x"`).
         *
         * @return `mergedIntoPreviousSyllable` to `openedNewSyllable`
         */
        internal fun classifyManualLetterInPreedit(
            preBefore: String,
            preAfter: String,
            aux: GlideAux,
            beforeSig: String,
            afterSig: String
        ): Pair<Boolean, Boolean> {
            if (beforeSig.isEmpty() || afterSig.isEmpty()) return false to false
            if (afterSig == beforeSig && preAfter == preBefore) return true to false
            val b = preBefore.trim { it.isSyllableDelimiter() }
            val a = preAfter.trim { it.isSyllableDelimiter() }
            if (b.isEmpty() || a.isEmpty()) return false to false
            val delimsBefore = b.count { it.isSyllableDelimiter() }
            val delimsAfter = a.count { it.isSyllableDelimiter() }
            val hasTrailingSingleLetter = a.length >= 2 &&
                a.last() in 'a'..'z' &&
                a[a.length - 2].isSyllableDelimiter()
            val openedNew = delimsAfter > delimsBefore || hasTrailingSingleLetter
            val mergedAsDirectAux = aux == GlideAux.Direct && !openedNew
            return mergedAsDirectAux to openedNew
        }
    }
}
