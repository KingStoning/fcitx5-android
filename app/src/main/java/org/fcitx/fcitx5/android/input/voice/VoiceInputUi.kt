/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.View
import android.widget.ImageView
import androidx.annotation.StringRes
import androidx.core.graphics.ColorUtils
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.constraintlayout.above
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.imageDrawable

/**
 * Covers the keyboard during voice input, so other keys cannot be pressed by accident
 */
class VoiceInputUi(override val ctx: Context, private val theme: Theme) : Ui {

    private val indicatorBackground = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
    }

    private val indicator = imageView {
        id = View.generateViewId()
        background = indicatorBackground
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageDrawable = ctx.drawable(R.drawable.ic_baseline_keyboard_voice_24)?.mutate()?.apply {
            setTint(theme.accentKeyTextColor)
        }
    }

    private val cancelBackground = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
    }

    private val cancelIcon = ctx.drawable(R.drawable.ic_baseline_close_24)?.mutate()

    /**
     * Far from the way of a finger that drifts up from the space key
     */
    val cancelButton = imageView {
        id = View.generateViewId()
        background = cancelBackground
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageDrawable = cancelIcon
        contentDescription = ctx.getString(android.R.string.cancel)
        // it's not a key
        isSoundEffectsEnabled = false
    }

    private val cancelLabel = textView {
        gravity = gravityCenter
        textSize = 14f
        setText(android.R.string.cancel)
        setTextColor(ColorUtils.setAlphaComponent(theme.popupTextColor, 0xb0))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val result = textView {
        id = View.generateViewId()
        gravity = gravityCenter
        textSize = 16f
        maxLines = 2
        // show the latest text
        ellipsize = TextUtils.TruncateAt.START
        setTextColor(theme.popupTextColor)
    }

    private val hint = textView {
        id = View.generateViewId()
        gravity = gravityCenter
        textSize = 14f
        setTextColor(ColorUtils.setAlphaComponent(theme.popupTextColor, 0xb0))
    }

    override val root = constraintLayout {
        visibility = View.GONE
        // must be opaque and consume all touch events
        setBackgroundColor(ColorUtils.setAlphaComponent(theme.popupBackgroundColor, 0xff))
        isClickable = true
        add(result, lParams(matchConstraints, matchConstraints) {
            topOfParent(dp(8))
            above(indicator, dp(8))
            centerHorizontally(dp(16))
        })
        add(indicator, lParams(dp(56), dp(56)) {
            topOfParent()
            bottomOfParent()
            centerHorizontally()
        })
        add(hint, lParams(matchConstraints, wrapContent) {
            below(indicator, dp(12))
            // leaves room for the label of the button
            centerHorizontally(dp(BUTTON_MARGIN + BUTTON_SIZE + 8))
        })
        add(cancelButton, lParams(dp(BUTTON_SIZE), dp(BUTTON_SIZE)) {
            topOfParent()
            bottomOfParent()
            startOfParent(dp(BUTTON_MARGIN))
        })
        add(cancelLabel, lParams(wrapContent, wrapContent) {
            below(cancelButton, dp(12))
            startToStart = cancelButton.id
            endToEnd = cancelButton.id
        })
    }

    private val location = IntArray(2)

    /** @param x relative to [view], which is in the same window */
    fun isOnCancelButton(view: View, x: Float, y: Float): Boolean {
        view.getLocationInWindow(location)
        val windowX = x + location[0]
        val windowY = y + location[1]
        // not that of the button, it may be scaled
        root.getLocationInWindow(location)
        val left = location[0] + cancelButton.left
        val top = location[1] + cancelButton.top
        // fingers cover the button, it doesn't have to be hit exactly
        val slop = ctx.dp(BUTTON_SLOP)
        return windowX >= left - slop && windowX <= left + cancelButton.width + slop &&
                windowY >= top - slop && windowY <= top + cancelButton.height + slop
    }

    private fun showCancelButton(active: Boolean) {
        cancelBackground.setColor(if (active) CANCEL_COLOR else theme.altKeyBackgroundColor)
        cancelIcon?.setTint(if (active) Color.WHITE else theme.altKeyTextColor)
        val scale = if (active) 1.25f else 1f
        cancelButton.animate().scaleX(scale).scaleY(scale).setDuration(80L).start()
    }

    private fun show(@StringRes hintRes: Int, active: Boolean, willCancel: Boolean) {
        root.visibility = View.VISIBLE
        root.contentDescription = ctx.getString(hintRes)
        hint.setText(hintRes)
        indicatorBackground.setColor(
            if (active) theme.accentKeyBackgroundColor
            else ColorUtils.setAlphaComponent(theme.accentKeyBackgroundColor, 0x80)
        )
        showCancelButton(willCancel)
    }

    fun showRecording(willCancel: Boolean) = show(
        if (willCancel) R.string.voice_release_to_cancel else R.string.voice_release_to_finish,
        active = !willCancel,
        willCancel
    )

    fun showRecognizing(willCancel: Boolean) {
        setLevel(0f)
        show(
            if (willCancel) R.string.voice_release_to_cancel else R.string.voice_recognizing,
            active = false,
            willCancel
        )
    }

    fun setText(text: String) {
        result.text = text
    }

    fun setLevel(level: Float) {
        val scale = 1f + 0.5f * level
        indicator.animate().scaleX(scale).scaleY(scale).setDuration(80L).start()
    }

    fun hide() {
        indicator.animate().cancel()
        indicator.scaleX = 1f
        indicator.scaleY = 1f
        cancelButton.animate().cancel()
        cancelButton.scaleX = 1f
        cancelButton.scaleY = 1f
        root.visibility = View.GONE
        // do not keep recognized text in memory
        result.text = ""
    }

    private companion object {
        // dp
        const val BUTTON_SIZE = 56
        const val BUTTON_MARGIN = 28
        const val BUTTON_SLOP = 16

        /** the same in all themes, because it means that something is discarded */
        const val CANCEL_COLOR = 0xffe53935.toInt()
    }
}
