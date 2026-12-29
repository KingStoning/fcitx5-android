/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.glide

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.radiusDrawable
import org.fcitx.fcitx5.android.utils.rippleDrawable
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.horizontalPadding

/**
 * Other possible results of the last glide, at the end of candidates row
 */
class GlideAlternativesUi(override val ctx: Context, private val theme: Theme) : Ui {

    var onSelect: ((Int) -> Unit)? = null

    private val margin = ctx.dp(3)

    private val chips = List(MAX_COUNT) { index ->
        ctx.textView {
            textSize = 17f
            gravity = gravityCenter
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            horizontalPadding = dp(7)
            setTextColor(theme.candidateTextColor)
            background = GradientDrawable().apply {
                cornerRadius = dp(8f)
                setColor(theme.altKeyBackgroundColor)
                setStroke(dp(1), theme.dividerColor)
            }
            foreground = rippleDrawable(theme.keyPressHighlightColor, radiusDrawable(dp(8f)))
            setOnClickListener {
                InputFeedbacks.hapticFeedback(it)
                onSelect?.invoke(index)
            }
        }
    }

    override val root = ctx.horizontalLayout {
        gravity = gravityCenter
        visibility = View.GONE
        chips.forEach {
            add(it, lParams(wrapContent, matchParent) {
                setMargins(margin, 2 * margin, margin, 2 * margin)
            })
        }
    }

    /**
     * shows as many of [texts] as possible in [maxWidth], but at least the first one
     * @return number of them
     */
    fun show(texts: List<String>, maxWidth: Int): Int {
        val minChipWidth = ctx.dp(MIN_CHIP_WIDTH_DP)
        var remaining = if (maxWidth > 0) {
            maxWidth
        } else {
            (fallbackBarWidth() * FALLBACK_MAX_WIDTH_PERCENT).toInt()
        }
        var full = false
        chips.forEachIndexed { i, chip ->
            val text = texts.getOrNull(i)
            val available = remaining - 2 * margin
            if (text != null && !full && (i == 0 || available >= minChipWidth)) {
                chip.text = text
                chip.maxWidth = maxOf(available, minChipWidth)
                val width = chip.naturalWidth()
                full = width > available && i > 0
                remaining -= width + 2 * margin
            } else {
                full = true
            }
            chip.visibility = if (full) View.GONE else View.VISIBLE
        }
        root.visibility = if (texts.isEmpty()) View.GONE else View.VISIBLE
        return chips.count { it.visibility == View.VISIBLE }
    }

    private fun fallbackBarWidth(): Int =
        root.width.takeIf { it > 0 }
            ?: generateSequence(root.parent as? View) { it.parent as? View }
                .firstNotNullOfOrNull { it.width.takeIf { w -> w > 0 } }
            ?: ctx.resources.displayMetrics.widthPixels

    private fun TextView.naturalWidth() =
        paint.measureText(text.toString()).toInt() + 1 + paddingLeft + paddingRight

    fun hide() {
        root.visibility = View.GONE
    }

    companion object {
        const val MAX_COUNT = 4
        private const val MIN_CHIP_WIDTH_DP = 36
        private const val FALLBACK_MAX_WIDTH_PERCENT = 0.55f
    }
}
