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
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.glide.GlideRecord
import org.fcitx.fcitx5.android.input.glide.GlideRecordStore
import org.fcitx.fcitx5.android.input.glide.GlideRecordStore.Selection
import org.fcitx.fcitx5.android.utils.applyNavBarInsetsBottomPadding
import org.fcitx.fcitx5.android.utils.formatDateTime
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp
import splitties.resources.styledColor
import splitties.resources.styledDrawable
import java.io.IOException

/**
 * The latest glides: their traces, which readings were offered, and what user did with them. Tapping one of them allows
 * to write down what it should have been.
 */
class GlideRecordsFragment : Fragment() {
    private val adapter = Adapter(::edit)
    private lateinit var empty: TextView
    private lateinit var tabs: TabLayout
    private var loadJob: Job? = null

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
        tabs = TabLayout(ctx).apply {
            SELECTIONS.forEach { addTab(newTab()) }
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) = load()
                override fun onTabUnselected(tab: TabLayout.Tab) {}
                override fun onTabReselected(tab: TabLayout.Tab) {}
            })
        }
        val content = FrameLayout(ctx).apply {
            addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(tabs, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    override fun onStart() {
        super.onStart()
        load()
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val ctx = requireContext()
            val counts = GlideRecordStore.count(ctx)
            listOf(
                getString(R.string.glide_records_normal, counts.normal),
                getString(R.string.glide_records_one_handed, counts.oneHanded),
                getString(R.string.glide_records_annotated, counts.annotated)
            ).forEachIndexed { i, text -> tabs.getTabAt(i)?.text = text }
            val records =
                GlideRecordStore.latest(ctx, SELECTIONS[tabs.selectedTabPosition.coerceAtLeast(0)], MAX_RECORDS)
            adapter.show(records)
            empty.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun edit(record: GlideRecord) {
        val ctx = requireContext()
        fun field(hint: Int, text: String?) = EditText(ctx).apply {
            setHint(hint)
            setText(text)
            // these glides are not about real input, and typing here must not add more records
            imeOptions = imeOptions or EditorInfoCompat.IME_FLAG_NO_PERSONALIZED_LEARNING
        }

        val wanted = field(R.string.glide_record_wanted, record.wanted).apply { setSingleLine() }
        val note = field(R.string.glide_record_note, record.note)
        // quicker than typing it, if it's there
        val suggestions = LinearLayout(ctx)
        record.results.map { it.text }.filter { it.isNotEmpty() }.distinct().take(MAX_SUGGESTIONS).forEach { text ->
            suggestions.addView(Button(ctx, null, android.R.attr.buttonBarButtonStyle).apply {
                this.text = text
                isAllCaps = false
                setOnClickListener { wanted.setText(text) }
            })
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TraceView(ctx).also { it.record = record }, LinearLayout.LayoutParams(MATCH_PARENT, dp(120)))
            addView(HorizontalScrollView(ctx).apply { addView(suggestions) })
            addView(wanted, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(note, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        fun change(block: suspend () -> Unit) {
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    block()
                } catch (e: IOException) {
                    ctx.toast(e)
                }
                load()
            }
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.glide_record_annotate)
            .setView(ScrollView(ctx).apply { addView(content) })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                change { GlideRecordStore.annotate(ctx, record, wanted.text.toString(), note.text.toString()) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.delete) { _, _ -> change { GlideRecordStore.delete(ctx, record) } }
            .show()
    }

    private class Holder(val trace: TraceView, val text: TextView, root: View) : RecyclerView.ViewHolder(root)

    private class Adapter(private val onClick: (GlideRecord) -> Unit) : RecyclerView.Adapter<Holder>() {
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
            }
            val root = LinearLayout(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                gravity = Gravity.CENTER_VERTICAL
                background = styledDrawable(android.R.attr.selectableItemBackground)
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
            holder.itemView.setOnClickListener { onClick(record) }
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
        private const val MAX_SUGGESTIONS = 8
        private val SELECTIONS = listOf(Selection.Normal, Selection.OneHanded, Selection.Annotated)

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
            record.wanted?.let {
                append('\n')
                append(getString(R.string.glide_record_wanted_is, it))
            }
            record.note?.let {
                append('\n')
                append(getString(R.string.glide_record_note_is, it))
            }
            append('\n')
            append(formatDateTime(record.time))
            if (record.oneHanded) {
                append(" · ")
                append(getString(R.string.one_handed_mode))
            }
        }
    }
}
