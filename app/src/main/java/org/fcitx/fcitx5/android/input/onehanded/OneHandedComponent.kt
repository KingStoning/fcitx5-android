/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.onehanded

import android.content.res.Configuration
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.OvalShape
import android.view.View
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.theme
import splitties.dimensions.dp
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.verticalLayout
import splitties.views.gravityCenter
import kotlin.math.max
import kotlin.math.min

/**
 * A narrower keyboard at one side of the screen, [view] has the buttons for the free strip at
 * the other side. The layout itself is up to [org.fcitx.fcitx5.android.input.InputView].
 */
class OneHandedComponent : UniqueViewComponent<OneHandedComponent, View>() {

    private val context by manager.context()
    private val theme by manager.theme()

    private val internalPrefs = AppPrefs.getInstance().internal
    private var enabled by internalPrefs.oneHandedMode
    private var left by internalPrefs.oneHandedLeft
    private val widthPercent by AppPrefs.getInstance().keyboard.oneHandedWidth

    /** there's no use for it in landscape, hands don't reach the middle anyway */
    val isAvailable
        get() = context.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE

    val isActive get() = enabled && isAvailable

    /** the keyboard is at the (physically) left side of the screen */
    val isLeft get() = left

    /** width of the part of the screen that isn't used by the keyboard */
    val stripWidth: Int
        get() {
            val screenWidth = context.resources.displayMetrics.widthPixels
            return max(screenWidth * (100 - widthPercent) / 100, context.dp(MIN_BUTTON_SIZE))
        }

    val keyboardWidth get() = context.resources.displayMetrics.widthPixels - stripWidth

    fun toggle() {
        enabled = !enabled
    }

    private fun button(@DrawableRes icon: Int, label: Int, onClick: () -> Unit) =
        ToolButton(context, icon, theme).apply {
            contentDescription = context.getString(label)
            // the strip may show a background image, on which the icon alone is hard to see
            foreground = background
            background = InsetDrawable(ShapeDrawable(OvalShape()).apply {
                paint.color = theme.altKeyBackgroundColor
            }, dp(4))
            setOnClickListener { onClick() }
        }

    private val switchSideButton by lazy {
        button(R.drawable.ic_baseline_keyboard_arrow_left_24, R.string.one_handed_switch_side) {
            left = !left
        }
    }

    private val leaveButton by lazy {
        button(R.drawable.ic_baseline_open_in_full_24, R.string.one_handed_leave) {
            enabled = false
        }
    }

    override val view: LinearLayout by lazy {
        context.verticalLayout {
            gravity = gravityCenter
            // touches beside the buttons belong to the padding below
            isClickable = false
            add(switchSideButton, lParams(0, 0))
            add(leaveButton, lParams(0, 0))
        }
    }

    /** @param keyboardHeight height available for the buttons */
    fun update(keyboardHeight: Int) {
        view.isVisible = isActive
        if (!isActive) return
        switchSideButton.setIcon(
            if (isLeft) R.drawable.ic_baseline_keyboard_arrow_right_24
            else R.drawable.ic_baseline_keyboard_arrow_left_24
        )
        // a thumb doesn't reach far beyond the keyboard
        val spare = max(0, stripWidth - context.dp(MAX_DISTANCE))
        view.setPadding(if (isLeft) 0 else spare, 0, if (isLeft) spare else 0, 0)
        val size = min(min(stripWidth, context.dp(MAX_BUTTON_SIZE)), keyboardHeight / 2)
        val gap = min(context.dp(24), keyboardHeight - 2 * size)
        switchSideButton.updateLayoutParams<LinearLayout.LayoutParams> {
            width = size
            height = size
            bottomMargin = gap
        }
        leaveButton.updateLayoutParams {
            width = size
            height = size
        }
    }

    private companion object {
        // dp
        const val MIN_BUTTON_SIZE = 48
        const val MAX_BUTTON_SIZE = 56
        const val MAX_DISTANCE = 96
    }
}
