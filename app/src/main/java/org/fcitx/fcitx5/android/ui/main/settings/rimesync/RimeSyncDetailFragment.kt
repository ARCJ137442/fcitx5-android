/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.ui.main.settings.rimesync

import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.rimesync.RimeSyncManager
import org.fcitx.fcitx5.android.data.rimesync.RimeSyncUiState
import org.fcitx.fcitx5.android.lib.sync.diff.UnifiedDiff
import org.fcitx.fcitx5.android.lib.sync.engine.Decisions
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.plan.FileResolution
import org.fcitx.fcitx5.android.lib.sync.plan.FileState
import org.fcitx.fcitx5.android.lib.sync.plan.VersionCandidate
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.formatDateTime
import org.fcitx.fcitx5.android.utils.lazyRoute
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import splitties.dimensions.dp
import splitties.resources.styledColor
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/** File-level plan and resolution controls. Selecting a choice only stages it; the list starts writes. */
class RimeSyncDetailFragment : Fragment() {

    private val args by lazyRoute<SettingsRoute.RimeSyncDetail>()

    private lateinit var content: LinearLayout

    private val path: String get() = args.path

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(20))
        }
        return ScrollView(ctx).apply {
            clipToPadding = false
            addView(content, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom + ctx.dp(16))
                insets
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                RimeSyncManager.state.collect(::render)
            }
        }
    }

    private fun render(state: RimeSyncUiState) {
        content.removeAllViews()
        val ctx = requireContext()
        val resolution = state.plan?.byPath(path)
        val localRecord = state.localFiles[path]

        addText(path, primary = true, monospace = true)
        addSection(getString(R.string.rime_sync_detail_local))
        addInfo(
            if (resolution == null) getString(R.string.rime_sync_state_unknown)
            else getString(resolution.state.labelRes()),
            resolution?.state?.tone(),
        )
        addRecord(localRecord, state.localBaseline[path]?.sha256)
        state.localTombstones[path]?.let {
            addInfo(getString(R.string.rime_sync_state_delete_pending), Tone.Warn)
            addInfo(it.lastSha256, monospace = true)
        }

        if (resolution == null) {
            addInfo(getString(R.string.rime_sync_diff_peer_unavailable), Tone.Muted)
        } else {
            addInfo(resolution.reason.ifBlank {
                getString(R.string.rime_sync_detail_no_resolution)
            })
            resolution.delete?.let { deletion ->
                val deletedBy = deletion.deletedBy.joinToString()
                val survivors = deletion.survivors.joinToString()
                addInfo(getString(R.string.rime_sync_detail_deleted_by, deletedBy))
                if (survivors.isNotBlank()) {
                    addInfo(getString(R.string.rime_sync_detail_survivors, survivors))
                }
            }

            addSection(getString(R.string.rime_sync_peers_section))
            resolution.devices.forEach { device ->
                val status = getString(device.status.labelRes())
                addInfo("${device.deviceName} · $status", device.status.tone())
                device.record?.let { addRecord(it, device.baseline?.sha256) }
                device.tombstone?.let {
                    addInfo(getString(R.string.rime_sync_state_delete_pending), Tone.Warn)
                }
            }

            if (resolution.state != FileState.SYNCED && resolution.state != FileState.DELETED) {
                addSection(getString(R.string.rime_sync_detail_resolution))
                addVersionChoices(resolution, state)
                addButton(getString(R.string.rime_sync_skip)) {
                    stageChoice(Decisions.Choice.Skip)
                }
                if (state.decisions.containsKey(path)) {
                    addButton(getString(R.string.rime_sync_clear_decision)) {
                        RimeSyncManager.clearDecision(path)
                    }
                }
                if (resolution.state == FileState.DELETE_PENDING ||
                    resolution.state == FileState.DELETE_CONFLICT
                ) {
                    addButton(getString(R.string.rime_sync_delete_all)) {
                        confirmDeleteEverywhere()
                    }
                }
            } else {
                addInfo(getString(R.string.rime_sync_detail_no_resolution), Tone.Muted)
            }
        }

        if (state.peerContents.containsKey(path)) {
            addButton(getString(R.string.rime_sync_diff_title), enabled = !state.busy) {
                navigateWithAnim(SettingsRoute.RimeSyncDiff(path))
            }
        }
        if (canApplyFromDetail(resolution, state)) {
            addButton(getString(R.string.rime_sync_apply_and_sync), enabled = !state.busy) {
                RimeSyncManager.sync(setOf(path))
                findNavController().popBackStack()
            }
        }
        if (localRecord != null || state.peerContents.containsKey(path)) {
            addInfo(getString(R.string.rime_sync_decision_staged_hint), Tone.Info)
        }
    }

    private fun addVersionChoices(resolution: FileResolution, state: RimeSyncUiState) {
        val choices = candidatesFor(resolution)
        if (choices.isEmpty()) {
            addInfo(getString(R.string.rime_sync_detail_not_present), Tone.Muted)
            return
        }
        val explicit = state.decisions[path] as? Decisions.Choice.Adopt
        val selectedHash = explicit?.sha256 ?: resolution.winner?.sha256
        val group = RadioGroup(requireContext()).apply {
            orientation = RadioGroup.VERTICAL
        }
        choices.forEach { candidate ->
            val sourceNames = candidate.deviceNames.joinToString().ifBlank {
                getString(R.string.rime_sync_detail_local)
            }
            val localId = state.deviceId
            val peerId = state.activePeer?.deviceId
            val label = when {
                localId in candidate.deviceIds && peerId != null && peerId in candidate.deviceIds ->
                    "${getString(R.string.rime_sync_keep_local)} / ${getString(R.string.rime_sync_keep_peer)}"
                localId in candidate.deviceIds -> getString(R.string.rime_sync_keep_local)
                peerId != null && peerId in candidate.deviceIds -> getString(R.string.rime_sync_keep_peer)
                else -> getString(R.string.rime_sync_restore_to, sourceNames)
            }
            val option = RadioButton(requireContext()).apply {
                id = View.generateViewId()
                text = String.format(
                    Locale.ROOT,
                    "%s\n%s · %s · %s",
                    label,
                    candidate.sha256,
                    formatSize(candidate.size),
                    formatDateTime(candidate.mtime),
                )
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(ctxDp(8), ctxDp(8), ctxDp(8), ctxDp(8))
                isChecked = candidate.sha256 == selectedHash
                setOnClickListener {
                    RimeSyncManager.setDecision(path, Decisions.Choice.Adopt(candidate.sha256))
                }
            }
            group.addView(option, RadioGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        content.addView(group, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        addInfo(getString(R.string.rime_sync_conflict_backup_hint), Tone.Muted)
    }

    private fun confirmDeleteEverywhere() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.rime_sync_delete_confirm_title)
            .setMessage(getString(R.string.rime_sync_delete_confirm_body, path))
            .setNegativeButton(R.string.rime_sync_cancel, null)
            .setPositiveButton(R.string.rime_sync_delete) { _, _ ->
                stageChoice(Decisions.Choice.DeleteEverywhere)
            }
            .show()
    }

    private fun stageChoice(choice: Decisions.Choice) {
        RimeSyncManager.setDecision(path, choice)
    }

    private fun addRecord(record: FileRecord?, baselineHash: String?) {
        if (record == null) {
            addInfo(getString(R.string.rime_sync_detail_not_present), Tone.Muted)
            return
        }
        addInfo("${getString(R.string.rime_sync_detail_hash)}: ${record.sha256}", monospace = true)
        addInfo("${getString(R.string.rime_sync_detail_size)}: ${formatSize(record.size)}")
        addInfo("${getString(R.string.rime_sync_detail_mtime)}: ${formatDateTime(record.mtime)}")
        baselineHash?.let {
            addInfo("${getString(R.string.rime_sync_detail_baseline)}: $it", monospace = true)
        }
    }

    private fun addSection(title: String) {
        val view = TextView(requireContext()).apply {
            text = title
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(requireContext().styledColor(android.R.attr.colorAccent))
            setPadding(0, ctxDp(16), 0, ctxDp(6))
        }
        content.addView(view, LinearLayout.LayoutParams(-1, -2))
    }

    private fun addInfo(text: String, tone: Tone? = null, monospace: Boolean = false) =
        addText(text, tone = tone, monospace = monospace)

    private fun addText(
        text: CharSequence,
        primary: Boolean = false,
        tone: Tone? = null,
        monospace: Boolean = false,
    ) {
        val ctx = requireContext()
        val view = TextView(ctx).apply {
            this.text = text
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (primary) 18f else 14f)
            setTextColor(tone?.color(ctx) ?: ctx.styledColor(
                if (primary) android.R.attr.textColorPrimary else android.R.attr.textColorSecondary
            ))
            if (monospace) typeface = android.graphics.Typeface.MONOSPACE
            maxLines = if (primary) 3 else 8
            ellipsize = if (primary) TextUtils.TruncateAt.MIDDLE else null
            setPadding(0, ctx.dp(5), 0, ctx.dp(5))
            setTextIsSelectable(true)
        }
        content.addView(view, LinearLayout.LayoutParams(-1, -2))
    }

    private fun addButton(label: String, enabled: Boolean = true, action: () -> Unit) {
        val button = Button(requireContext()).apply {
            text = label
            gravity = Gravity.CENTER
            isEnabled = enabled
            setOnClickListener { action() }
        }
        content.addView(button, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = ctxDp(4)
        })
    }

    private fun ctxDp(value: Int): Int = requireContext().dp(value)

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
    }

    private fun canApplyFromDetail(
        resolution: FileResolution?,
        state: RimeSyncUiState,
    ): Boolean {
        if (resolution == null || resolution.state == FileState.SYNCED ||
            resolution.state == FileState.DELETED
        ) return false
        return when (val choice = state.decisions[path]) {
            Decisions.Choice.Skip -> false
            null -> resolution.winner != null && !resolution.needsUserChoice &&
                    resolution.state != FileState.DELETE_PENDING &&
                    resolution.state != FileState.DELETE_CONFLICT
            else -> choice == Decisions.Choice.DeleteEverywhere ||
                    choice is Decisions.Choice.Adopt
        }
    }
}

private fun candidatesFor(resolution: FileResolution): List<VersionCandidate> {
    if (resolution.candidates.isNotEmpty()) return resolution.candidates
    return resolution.devices.mapNotNull { device ->
        device.record?.let { device.deviceId to (device.deviceName to it) }
    }.groupBy { (_, value) -> value.second.sha256 }
        .map { (sha, entries) ->
            val records = entries.map { it.second.second }
            VersionCandidate(
                sha256 = sha,
                size = records.first().size,
                mtime = records.maxOf { it.mtime },
                deviceIds = entries.map { it.first },
                deviceNames = entries.map { it.second.first },
            )
        }
}

private sealed interface DiffLoad {
    data class Ready(val result: UnifiedDiff.Result, val localSize: Long, val peerSize: Long) : DiffLoad
    data class TooLarge(val localSize: Long, val peerSize: Long) : DiffLoad
    data object PeerUnavailable : DiffLoad
}

/** Read-only local-vs-peer diff. Large or binary files degrade to a summary. */
class RimeSyncDiffFragment : Fragment() {

    private val args by lazyRoute<SettingsRoute.RimeSyncDiff>()

    private lateinit var body: LinearLayout

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(16))
        }
        return ScrollView(ctx).apply {
            clipToPadding = false
            addView(body, ViewGroup.LayoutParams(-1, -2))
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom + ctx.dp(16))
                insets
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        body.addView(TextView(requireContext()).apply {
            text = args.path
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(requireContext().styledColor(android.R.attr.textColorSecondary))
        }, LinearLayout.LayoutParams(-1, -2))
        body.addView(TextView(requireContext()).apply {
            text = getString(R.string.rime_sync_loading)
            setTextColor(requireContext().styledColor(android.R.attr.textColorSecondary))
            setPadding(0, requireContext().dp(16), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { loadDiff(args.path) }
            render(loaded)
        }
    }

    private suspend fun loadDiff(path: String): DiffLoad {
        val peer = RimeSyncManager.state.value.peerContents[path] ?: return DiffLoad.PeerUnavailable
        val file = RimeSyncManager.localFile(path)
        val localSize = file?.takeIf { it.isFile }?.length() ?: 0L
        val peerSize = peer.size.toLong()
        if (localSize > UnifiedDiff.MAX_BYTES || peer.size > UnifiedDiff.MAX_BYTES) {
            return DiffLoad.TooLarge(localSize, peerSize)
        }
        val local = if (file?.isFile == true) readBounded(file) else byteArrayOf()
        if (local == null) return DiffLoad.TooLarge(file?.length() ?: localSize, peerSize)
        val result = withContext(Dispatchers.Default) {
            UnifiedDiff.diff(local, peer)
        }
        return DiffLoad.Ready(result, localSize, peerSize)
    }

    /** The length check alone can race with a writer, so cap the actual read too. */
    private fun readBounded(file: File): ByteArray? {
        val out = ByteArrayOutputStream()
        file.inputStream().use { input ->
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (total + count > UnifiedDiff.MAX_BYTES) return null
                out.write(buffer, 0, count)
                total += count
            }
        }
        return out.toByteArray()
    }

    private fun render(loaded: DiffLoad) {
        while (body.childCount > 1) body.removeViewAt(body.childCount - 1)
        when (loaded) {
            DiffLoad.PeerUnavailable -> addMessage(R.string.rime_sync_diff_peer_unavailable)
            is DiffLoad.TooLarge -> addMessage(
                R.string.rime_sync_diff_too_large,
                "${formatSize(loaded.localSize)} / ${formatSize(loaded.peerSize)}",
            )
            is DiffLoad.Ready -> renderResult(loaded)
        }
        if (loaded is DiffLoad.Ready) renderVersionChoices()
    }

    private fun renderResult(loaded: DiffLoad.Ready) {
        val ctx = requireContext()
        when (val result = loaded.result) {
            UnifiedDiff.Result.Identical -> addMessage(R.string.rime_sync_diff_identical)
            UnifiedDiff.Result.Binary -> addMessage(R.string.rime_sync_diff_binary)
            is UnifiedDiff.Result.TooLarge -> addMessage(
                R.string.rime_sync_diff_too_large,
                "${formatSize(loaded.localSize)} / ${formatSize(loaded.peerSize)}",
            )
            is UnifiedDiff.Result.TooComplex -> addMessage(R.string.rime_sync_diff_too_complex)
            is UnifiedDiff.Result.Text -> {
                addMessage(R.string.rime_sync_diff_counts, result.added, result.removed)
                val document = SpannableStringBuilder()
                result.hunks.forEach { hunk ->
                    appendStyled(document, "@@ -${hunk.oldStart},${hunk.oldCount} +${hunk.newStart},${hunk.newCount} @@\n", ctx.styledColor(android.R.attr.textColorSecondary))
                    hunk.lines.forEach { line ->
                        when (line) {
                            is UnifiedDiff.Line.Context ->
                                appendStyled(document, "  ${line.oldNo}:${line.newNo}  ${line.text}\n", ctx.styledColor(android.R.attr.textColorPrimary))
                            is UnifiedDiff.Line.Added ->
                                appendStyled(document, "+ ${line.newNo}      ${line.text}\n", ctx.getColor(R.color.rime_sync_ok))
                            is UnifiedDiff.Line.Removed ->
                                appendStyled(document, "- ${line.oldNo}      ${line.text}\n", ctx.getColor(R.color.rime_sync_conflict))
                        }
                    }
                }
                body.addView(TextView(ctx).apply {
                    text = document
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextIsSelectable(true)
                    setPadding(0, ctx.dp(12), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
            }
        }
    }

    private fun renderVersionChoices() {
        val state = RimeSyncManager.state.value
        val resolution = state.plan?.byPath(args.path) ?: return
        val choices = candidatesFor(resolution)
        if (choices.isEmpty()) return
        addMessage(R.string.rime_sync_detail_resolution)
        choices.forEach { candidate ->
            val sourceNames = candidate.deviceNames.joinToString()
            val label = when {
                state.deviceId in candidate.deviceIds ->
                    getString(R.string.rime_sync_keep_local)
                state.activePeer?.deviceId?.let { it in candidate.deviceIds } == true ->
                    getString(R.string.rime_sync_keep_peer)
                else -> getString(R.string.rime_sync_restore_to, sourceNames)
            }
            val button = Button(requireContext()).apply {
                text = label
                isEnabled = !state.busy
                setOnClickListener {
                    RimeSyncManager.setDecision(
                        args.path,
                        Decisions.Choice.Adopt(candidate.sha256),
                    )
                    findNavController().popBackStack()
                }
            }
            body.addView(button, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun appendStyled(document: SpannableStringBuilder, text: String, color: Int) {
        val start = document.length
        document.append(text)
        document.setSpan(
            ForegroundColorSpan(color),
            start,
            document.length,
            SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }

    private fun addMessage(resource: Int, vararg args: Any) {
        val ctx = requireContext()
        val text = TextView(ctx).apply {
            this.text = if (args.isEmpty()) getString(resource) else getString(resource, *args)
            setTextColor(ctx.styledColor(android.R.attr.textColorSecondary))
            setPadding(0, ctx.dp(16), 0, 0)
        }
        body.addView(text, LinearLayout.LayoutParams(-1, -2))
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
    }
}
