/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.textView
import splitties.views.gravityCenter
import splitties.views.horizontalPadding
import splitties.views.verticalPadding

/**
 * A bubble above the finger, lives in a full screen [container]
 */
class GlidePreviewUi(
    override val ctx: Context,
    theme: Theme,
    private val container: ViewGroup
) : Ui {
    private val gap = ctx.dp(36)
    private val margin = ctx.dp(4)
    private val containerLocation = intArrayOf(0, 0)

    override val root = ctx.textView {
        textSize = 23f
        gravity = gravityCenter
        maxLines = 1
        // the latest text matters most
        ellipsize = TextUtils.TruncateAt.START
        horizontalPadding = dp(14)
        verticalPadding = dp(6)
        setTextColor(theme.popupTextColor)
        background = GradientDrawable().apply {
            cornerRadius = dp(8f)
            setColor(theme.popupBackgroundColor)
        }
        elevation = dp(2f)
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** @param x and [y] are the position of the finger in window */
    fun show(text: String, x: Float, y: Float) {
        if (root.parent !== container) {
            (root.parent as? ViewGroup)?.removeView(root)
            container.addView(root, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        if (!root.text.contentEquals(text)) root.text = text
        root.visibility = View.VISIBLE
        root.maxWidth = container.width - 2 * margin
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        root.measure(unspecified, unspecified)
        width = root.measuredWidth
        height = root.measuredHeight
        move(x, y)
    }

    private var width = 0
    private var height = 0

    fun move(x: Float, y: Float) {
        if (root.visibility != View.VISIBLE) return
        container.getLocationInWindow(containerLocation)
        val left = x - containerLocation[0] - width / 2f
        val top = y - containerLocation[1] - gap - height
        // container may have moved up with the top of window
        root.translationX = left.coerceIn(margin.toFloat(), maxOf(margin, container.width - margin - width).toFloat())
        root.translationY = top.coerceAtLeast(margin.toFloat())
    }

    fun hide() {
        root.visibility = View.GONE
    }

    fun detach() {
        (root.parent as? ViewGroup)?.removeView(root)
    }
}
