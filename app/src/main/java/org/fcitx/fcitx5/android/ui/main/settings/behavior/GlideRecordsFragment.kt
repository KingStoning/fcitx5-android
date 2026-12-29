/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.glide.GlideRecord
import org.fcitx.fcitx5.android.input.glide.GlideRecordStore
import org.fcitx.fcitx5.android.utils.applyNavBarInsetsBottomPadding
import org.fcitx.fcitx5.android.utils.formatDateTime
import splitties.dimensions.dp
import splitties.resources.styledColor

/** The latest glides: their traces, which readings were offered, and what user did with them */
class GlideRecordsFragment : Fragment() {
    private val adapter = Adapter()
    private lateinit var empty: TextView

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val list = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@GlideRecordsFragment.adapter
            applyNavBarInsetsBottomPadding()
        }
        empty = TextView(ctx).apply {
            setText(R.string.glide_records_empty)
            gravity = Gravity.CENTER
            visibility = View.GONE
            val padding = dp(32)
            setPadding(padding, padding, padding, padding)
        }
        return FrameLayout(ctx).apply {
            addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    override fun onStart() {
        super.onStart()
        viewLifecycleOwner.lifecycleScope.launch {
            val records = GlideRecordStore.latest(requireContext(), MAX_RECORDS)
            adapter.show(records)
            empty.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private class Holder(val trace: TraceView, val text: TextView, root: View) : RecyclerView.ViewHolder(root)

    private class Adapter : RecyclerView.Adapter<Holder>() {
        private var records = emptyList<GlideRecord>()

        @SuppressLint("NotifyDataSetChanged")
        fun show(records: List<GlideRecord>) {
            this.records = records
            notifyDataSetChanged()
        }

        override fun getItemCount() = records.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val trace = TraceView(ctx)
            val text = TextView(ctx).apply {
                textSize = 14f
                setTextIsSelectable(true)
            }
            val root = LinearLayout(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
                addView(trace, LinearLayout.LayoutParams(dp(148), dp(84)).apply { marginEnd = dp(12) })
                addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
            return Holder(trace, text, root)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val record = records[position]
            holder.trace.record = record
            holder.text.text = holder.text.context.describe(record)
        }
    }

    /** The trace on the keys, with a dot where it began */
    private class TraceView(context: Context) : View(context) {
        var record: GlideRecord? = null
            set(value) {
                field = value
                invalidate()
            }

        private val path = Path()
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = styledColor(android.R.attr.colorAccent)
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = line.color }
        private val letter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            color = styledColor(android.R.attr.textColorSecondary)
        }

        override fun onDraw(canvas: Canvas) {
            val r = record ?: return
            if (r.x.isEmpty() || r.y.size < r.x.size || r.keyX.size < 26 || r.keyY.size < 26) return
            // the trace may leave the letters
            val left = minOf(r.keyX.min() - r.keyWidth / 2, r.x.min())
            val right = maxOf(r.keyX.max() + r.keyWidth / 2, r.x.max())
            val top = minOf(r.keyY.min() - r.keyHeight / 2, r.y.min())
            val bottom = maxOf(r.keyY.max() + r.keyHeight / 2, r.y.max())
            if (right <= left || bottom <= top) return
            val margin = dp(3f)
            val scale = minOf((width - 2 * margin) / (right - left), (height - 2 * margin) / (bottom - top))
            val dx = (width - (right - left) * scale) / 2
            val dy = (height - (bottom - top) * scale) / 2
            fun x(value: Int) = dx + (value - left) * scale
            fun y(value: Int) = dy + (value - top) * scale
            letter.textSize = minOf(r.keyWidth, r.keyHeight) * scale * 0.8f
            for (i in 0 until 26) {
                canvas.drawText(('a' + i).toString(), x(r.keyX[i]), y(r.keyY[i]) + letter.textSize / 3, letter)
            }
            path.rewind()
            for (i in r.x.indices) if (i == 0) path.moveTo(x(r.x[0]), y(r.y[0])) else path.lineTo(x(r.x[i]), y(r.y[i]))
            canvas.drawPath(path, line)
            canvas.drawCircle(x(r.x[0]), y(r.y[0]), dp(4f), dot)
        }
    }

    companion object {
        private const val MAX_RECORDS = 300

        private fun Context.describe(record: GlideRecord) = buildString {
            val names = record.results.associate { it.keys to it.text }
            fun name(keys: String) = names[keys]?.takeIf { it.isNotEmpty() }?.let { "$it ($keys)" } ?: keys
            append(record.entered?.let { getString(R.string.glide_record_recognized, name(it)) }
                ?: getString(R.string.glide_record_failed))
            val offered = record.offered.take(record.visible).mapNotNull(record.results::getOrNull)
            if (offered.isNotEmpty()) {
                append('\n')
                append(getString(R.string.glide_record_offered, offered.joinToString("  ") { it.text }))
                append('\n')
                append(
                    if (record.picked.isEmpty()) getString(R.string.glide_record_not_picked)
                    else getString(R.string.glide_record_picked, name(record.picked.last()))
                )
            }
            val outcome = when (record.outcome) {
                GlideRecord.Outcome.Undone -> R.string.glide_record_undone
                GlideRecord.Outcome.Corrected -> R.string.glide_record_corrected
                else -> null
            }
            outcome?.let {
                append('\n')
                append(getString(it))
            }
            record.committed?.let {
                append('\n')
                append(getString(R.string.glide_record_committed, it))
            }
            append('\n')
            append(formatDateTime(record.time))
        }
    }
}
