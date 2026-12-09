/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.ui.main.settings.rimesync

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.lib.sync.plan.DeviceFileStatus
import org.fcitx.fcitx5.android.lib.sync.plan.FileState
import splitties.dimensions.dp
import splitties.resources.styledColor
import splitties.resources.styledDimenPxSize
import splitties.resources.styledDrawable
import splitties.views.dsl.constraintlayout.bottomToBottomOf
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.endToEndOf
import splitties.views.dsl.constraintlayout.endToStartOf
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.startToEndOf
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.constraintlayout.topToBottomOf
import splitties.views.dsl.constraintlayout.topToTopOf
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.setPaddingDp

/** Colour families used by dots, icons and state labels. */
enum class Tone {
    Neutral, Ok, Warn, Danger, Info, Muted;

    @ColorInt
    fun color(ctx: Context): Int = when (this) {
        Neutral -> ctx.styledColor(android.R.attr.colorControlNormal)
        Ok -> ContextCompat.getColor(ctx, R.color.rime_sync_ok)
        Warn -> ContextCompat.getColor(ctx, R.color.rime_sync_pending)
        Danger -> ContextCompat.getColor(ctx, R.color.rime_sync_conflict)
        Info -> ContextCompat.getColor(ctx, R.color.rime_sync_absent)
        Muted -> ContextCompat.getColor(ctx, R.color.rime_sync_deleted)
    }
}

fun FileState.tone(): Tone = when (this) {
    FileState.SYNCED -> Tone.Ok
    FileState.PENDING -> Tone.Warn
    FileState.MISSING -> Tone.Info
    FileState.CONFLICT, FileState.DELETE_CONFLICT, FileState.DELETE_PENDING -> Tone.Danger
    FileState.DELETED -> Tone.Muted
}

@StringRes
fun FileState.labelRes(): Int = when (this) {
    FileState.SYNCED -> R.string.rime_sync_state_synced
    FileState.PENDING -> R.string.rime_sync_state_pending
    FileState.MISSING -> R.string.rime_sync_state_missing
    FileState.CONFLICT -> R.string.rime_sync_state_conflict
    FileState.DELETE_PENDING -> R.string.rime_sync_state_delete_pending
    FileState.DELETE_CONFLICT -> R.string.rime_sync_state_delete_conflict
    FileState.DELETED -> R.string.rime_sync_state_deleted
}

fun DeviceFileStatus.tone(): Tone = when (this) {
    DeviceFileStatus.IN_SYNC -> Tone.Ok
    DeviceFileStatus.BEHIND, DeviceFileStatus.MODIFIED -> Tone.Warn
    DeviceFileStatus.ABSENT -> Tone.Info
    DeviceFileStatus.DELETED -> Tone.Muted
    DeviceFileStatus.TO_BE_DELETED -> Tone.Danger
}

@StringRes
fun DeviceFileStatus.labelRes(): Int = when (this) {
    DeviceFileStatus.IN_SYNC -> R.string.rime_sync_state_synced
    DeviceFileStatus.BEHIND -> R.string.rime_sync_state_pending
    DeviceFileStatus.MODIFIED -> R.string.rime_sync_state_pending
    DeviceFileStatus.ABSENT -> R.string.rime_sync_state_missing
    DeviceFileStatus.DELETED -> R.string.rime_sync_state_deleted
    DeviceFileStatus.TO_BE_DELETED -> R.string.rime_sync_state_delete_pending
}

/** One entry of the flattened list. */
sealed interface SyncItem {

    /** Stable identity, so a re-render keeps scroll position and ripples sane. */
    val key: String

    data class Section(
        override val key: String,
        val title: String,
        val trailing: String? = null,
    ) : SyncItem

    data class Row(
        override val key: String,
        @DrawableRes val icon: Int,
        val tone: Tone = Tone.Neutral,
        val title: String,
        val summary: String? = null,
        val trailing: String? = null,
        @DrawableRes val trailingIcon: Int? = null,
        val chevron: Boolean = false,
        /** Indentation for tree rows. */
        val depth: Int = 0,
        /** Draws the status dot as a badge on the icon; ignored when [radio] is set. */
        val dot: Boolean = false,
        /** Selection mode: null keeps the normal icon, otherwise on/off radio. */
        val radio: Boolean? = null,
        val enabled: Boolean = true,
        val onClick: (() -> Unit)? = null,
        val onLongClick: (() -> Unit)? = null,
    ) : SyncItem

    data class Toggle(
        override val key: String,
        @DrawableRes val icon: Int,
        val title: String,
        val summary: String?,
        val checked: Boolean,
        val enabled: Boolean = true,
        val onCheckedChange: (Boolean) -> Unit,
    ) : SyncItem

    data class Note(
        override val key: String,
        val text: String,
        val tone: Tone = Tone.Neutral,
    ) : SyncItem

    /** One or more buttons on a single line, as used by the delete bar. */
    data class Actions(
        override val key: String,
        val buttons: List<Pair<String, () -> Unit>>,
    ) : SyncItem
}

/**
 * Flat list adapter: every item type is its own [Ui] and the view holder keeps
 * the Ui, which is the same shape `ThemeListAdapter` uses for its thumbnails.
 */
class RimeSyncAdapter : RecyclerView.Adapter<RimeSyncAdapter.ViewHolder>() {

    class ViewHolder(val ui: ItemUi) : RecyclerView.ViewHolder(ui.root)

    private val items = ArrayList<SyncItem>()

    /**
     * The whole page is rebuilt from one state object, so rows have no stable
     * payload a diffing callback could target; a full invalidate is the honest
     * signal. The list is small and only redraws on a state change.
     */
    @SuppressLint("NotifyDataSetChanged")
    fun submit(next: List<SyncItem>) {
        items.clear()
        items.addAll(next)
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is SyncItem.Section -> T_SECTION
        is SyncItem.Row -> T_ROW
        is SyncItem.Toggle -> T_TOGGLE
        is SyncItem.Note -> T_NOTE
        is SyncItem.Actions -> T_ACTIONS
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val ctx = parent.context
        val ui = when (viewType) {
            T_SECTION -> SectionUi(ctx)
            T_ROW -> RowUi(ctx)
            T_TOGGLE -> ToggleUi(ctx)
            T_NOTE -> NoteUi(ctx)
            else -> ActionsUi(ctx)
        }
        // The rows are ConstraintLayouts built with wrap_content in mind. Left
        // as-is inside a RecyclerView they are measured in the wrap pass, where
        // the parent's width is still unknown and `matchConstraints` children
        // collapse — on a device this showed up as rows 30 px wide and several
        // hundred px tall. Handing the list an explicit full-width param makes
        // the measure pass exact.
        ui.root.layoutParams = RecyclerView.LayoutParams(
            RecyclerView.LayoutParams.MATCH_PARENT,
            RecyclerView.LayoutParams.WRAP_CONTENT,
        )
        return ViewHolder(ui)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.ui.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    companion object {
        const val T_SECTION = 0
        const val T_ROW = 1
        const val T_TOGGLE = 2
        const val T_NOTE = 3
        const val T_ACTIONS = 4
    }
}

abstract class ItemUi(override val ctx: Context) : Ui {
    abstract fun bind(item: SyncItem)
}

/* ------------------------------------------------------------------ rows */

private class SectionUi(ctx: Context) : ItemUi(ctx) {

    private val title = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(ctx.styledColor(android.R.attr.colorAccent))
        gravity = Gravity.CENTER_VERTICAL
    }

    private val trailing = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(ctx.styledColor(android.R.attr.textColorSecondary))
        gravity = Gravity.CENTER_VERTICAL
    }

    override val root = constraintLayout {
        setPaddingDp(16, 18, 16, 6)
    }

    init {
        with(root) {
            add(title, lParams {
                width = matchConstraints
                height = wrapContent
                startOfParent(0)
                endToStartOf(trailing, ctx.dp(8))
                topOfParent()
            })
            add(trailing, lParams {
                width = wrapContent
                height = wrapContent
                endOfParent(0)
                topToTopOf(title)
            })
        }
    }

    override fun bind(item: SyncItem) {
        item as SyncItem.Section
        title.text = item.title
        trailing.isVisible = item.trailing != null
        trailing.text = item.trailing
    }
}

private class RowUi(ctx: Context) : ItemUi(ctx) {

    private val icon = imageView {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    /**
     * Status is drawn as a badge on the icon rather than in its own column: a
     * separate dot column would indent every row that has no status by its
     * width, which reads as a layout bug in a tree.
     */
    private val dot = view(::View)

    private val title = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val summary = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(ctx.styledColor(android.R.attr.textColorSecondary))
    }

    private val trailing = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(ctx.styledColor(android.R.attr.textColorSecondary))
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
    }

    private val trailingIcon = imageView {
        scaleType = ImageView.ScaleType.FIT_CENTER
        imageTintList = ColorStateList.valueOf(ctx.styledColor(android.R.attr.textColorSecondary))
    }

    private val chevron = imageView {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setImageResource(R.drawable.ic_baseline_keyboard_arrow_right_24)
        imageTintList = ColorStateList.valueOf(ctx.styledColor(android.R.attr.textColorSecondary))
    }

    override val root = constraintLayout {
        minHeight = ctx.styledDimenPxSize(android.R.attr.listPreferredItemHeight)
        foreground = styledDrawable(android.R.attr.selectableItemBackground)
    }

    init {
        with(root) {
            add(icon, lParams(ctx.dp(24), ctx.dp(24)) {
                startOfParent(0)
                endToStartOf(title, ctx.dp(12))
                centerVertically()
            })
            add(dot, lParams(ctx.dp(9), ctx.dp(9)) {
                endToEndOf(icon, ctx.dp(1))
                bottomToBottomOf(icon, ctx.dp(1))
            })
            add(title, lParams {
                width = matchConstraints
                height = wrapContent
                startToEndOf(icon, ctx.dp(12))
                topToTopOf(root, ctx.dp(8))
                endToStartOf(trailing, ctx.dp(8))
            })
            add(summary, lParams {
                width = matchConstraints
                height = wrapContent
                topToBottomOf(title, ctx.dp(2))
                startToEndOf(icon, ctx.dp(12))
                endToStartOf(trailing, ctx.dp(8))
            })
            add(trailing, lParams {
                width = wrapContent
                height = wrapContent
                endToStartOf(trailingIcon, ctx.dp(4))
                centerVertically()
            })
            add(trailingIcon, lParams(ctx.dp(24), ctx.dp(24)) {
                endToStartOf(chevron, ctx.dp(4))
                centerVertically()
            })
            add(chevron, lParams(ctx.dp(24), ctx.dp(24)) {
                endOfParent(ctx.dp(12))
                centerVertically()
            })
        }
    }

    override fun bind(item: SyncItem) {
        item as SyncItem.Row
        root.setPaddingRelative(ctx.dp(16 + item.depth * 18), ctx.dp(8), ctx.dp(16), ctx.dp(8))
        val radio = item.radio
        if (radio == null) {
            icon.setImageResource(item.icon)
            icon.imageTintList = ColorStateList.valueOf(item.tone.color(ctx))
            dot.isVisible = item.dot
            if (item.dot) {
                dot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(item.tone.color(ctx))
                }
            }
        } else {
            icon.setImageResource(
                if (radio) R.drawable.ic_rime_sync_radio_on_24
                else R.drawable.ic_rime_sync_radio_off_24
            )
            icon.imageTintList = ColorStateList.valueOf(
                if (radio) ctx.styledColor(android.R.attr.colorAccent) else item.tone.color(ctx)
            )
            dot.isVisible = false
        }
        title.text = item.title
        summary.isVisible = !item.summary.isNullOrEmpty()
        summary.text = item.summary
        trailing.isVisible = item.trailing != null
        trailing.text = item.trailing
        trailingIcon.isVisible = item.trailingIcon != null
        item.trailingIcon?.let { trailingIcon.setImageResource(it) }
        chevron.isVisible = item.chevron
        root.isEnabled = item.enabled
        root.alpha = if (item.enabled) 1f else 0.45f
        val onClick = item.onClick
        root.setOnClickListener(if (onClick == null) null else View.OnClickListener { onClick() })
        val onLongClick = item.onLongClick
        root.setOnLongClickListener(
            if (onLongClick == null) null else View.OnLongClickListener {
                onLongClick()
                true
            }
        )
    }
}

private class ToggleUi(ctx: Context) : ItemUi(ctx) {

    private val icon = imageView {
        scaleType = ImageView.ScaleType.FIT_CENTER
        imageTintList = ColorStateList.valueOf(ctx.styledColor(android.R.attr.colorControlNormal))
    }

    private val title = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
    }

    private val summary = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(ctx.styledColor(android.R.attr.textColorSecondary))
    }

    private val switch = view(::SwitchCompat)

    override val root = constraintLayout {
        minHeight = ctx.styledDimenPxSize(android.R.attr.listPreferredItemHeight)
        setPaddingDp(16, 8, 16, 8)
    }

    init {
        with(root) {
            add(icon, lParams(ctx.dp(24), ctx.dp(24)) {
                startOfParent(0)
                centerVertically()
            })
            add(title, lParams {
                width = matchConstraints
                height = wrapContent
                startToEndOf(icon, ctx.dp(16))
                endToStartOf(switch, ctx.dp(8))
                topToTopOf(root, ctx.dp(12))
            })
            add(summary, lParams {
                width = matchConstraints
                height = wrapContent
                topToBottomOf(title, ctx.dp(2))
                startToEndOf(icon, ctx.dp(16))
                endToStartOf(switch, ctx.dp(8))
            })
            add(switch, lParams(ctx.dp(52), ctx.dp(32)) {
                endOfParent(0)
                centerVertically()
            })
        }
    }

    override fun bind(item: SyncItem) {
        item as SyncItem.Toggle
        icon.setImageResource(item.icon)
        title.text = item.title
        summary.isVisible = !item.summary.isNullOrEmpty()
        summary.text = item.summary
        switch.isEnabled = item.enabled
        switch.setOnCheckedChangeListener(null)
        switch.isChecked = item.checked
        switch.setOnCheckedChangeListener { _, checked -> item.onCheckedChange(checked) }
    }
}

private class NoteUi(ctx: Context) : ItemUi(ctx) {

    private val text = textView {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
    }

    override val root = constraintLayout {
        setPaddingDp(16, 10, 16, 10)
    }

    init {
        with(root) {
            add(text, lParams {
                width = matchConstraints
                height = wrapContent
                startOfParent(0)
                endOfParent(0)
                topOfParent()
            })
        }
    }

    override fun bind(item: SyncItem) {
        item as SyncItem.Note
        text.text = item.text
        text.setTextColor(
            if (item.tone == Tone.Neutral) ctx.styledColor(android.R.attr.textColorSecondary)
            else item.tone.color(ctx)
        )
    }
}

private class ActionsUi(ctx: Context) : ItemUi(ctx) {

    /** Plain Android views: the button count varies, so weights beat a DSL. */
    override val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPaddingDp(16, 4, 16, 8)
    }

    override fun bind(item: SyncItem) {
        item as SyncItem.Actions
        root.removeAllViews()
        item.buttons.forEachIndexed { index, (label, action) ->
            val button = Button(ctx).apply {
                text = label
                setOnClickListener { action() }
            }
            root.addView(
                button,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = ctx.dp(8)
                }
            )
        }
    }
}

/** Hash columns and timestamps read better in a fixed-width face. */
fun TextView.useMonospace() {
    typeface = Typeface.MONOSPACE
}
