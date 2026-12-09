/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.ui.main.settings.rimesync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.MarginLayoutParams
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.rimesync.DropPrefs
import org.fcitx.fcitx5.android.data.rimesync.DropUiState
import org.fcitx.fcitx5.android.data.rimesync.PeerView
import org.fcitx.fcitx5.android.data.rimesync.RimeDeployer
import org.fcitx.fcitx5.android.data.rimesync.RimeDropManager
import org.fcitx.fcitx5.android.data.rimesync.RimeSyncManager
import org.fcitx.fcitx5.android.data.rimesync.RimeSyncUiState
import org.fcitx.fcitx5.android.lib.sync.drop.DropResult
import org.fcitx.fcitx5.android.lib.sync.plan.FileResolution
import org.fcitx.fcitx5.android.lib.sync.plan.FileState
import org.fcitx.fcitx5.android.lib.sync.plan.SyncPlan
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.formatDateTime
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp
import splitties.resources.styledColor
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.add
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import splitties.views.dsl.recyclerview.recyclerView
import splitties.views.recyclerview.verticalLayoutManager
import java.util.Locale

/**
 * The sync screen.
 *
 * One flat list holds the whole page (group, devices, file tree, last round);
 * the FAB starts a round. Long-pressing a file row switches the tree into
 * selection mode, where the FAB syncs only the selected paths.
 */
class RimeSyncFragment : Fragment() {

    private lateinit var adapter: RimeSyncAdapter

    private lateinit var fab: FloatingActionButton

    private var lastError: String? = null

    private var lastNotice: String? = null

    /** Folders the user collapsed; everything else is expanded. */
    private val collapsed = HashSet<String>()

    /** Paths selected for a partial round; empty means not in selection mode. */
    private val selected = LinkedHashSet<String>()

    private var selectionMode = false

    private var dropState = DropUiState()

    private val pickDropTree = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val ctx = requireContext()
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(uri, flags)
            RimeDropManager.setTree(uri)
            // Choosing a folder is the one automatic import that is clearly
            // intended: the user picked this tree just now, so whatever is in
            // it is what they want to see happen.
            RimeDropManager.importIfNew(quiet = false)
        }.onFailure {
            ctx.toast(R.string.rime_drop_need_permission)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RimeSyncManager.open()
        requireActivity().addMenuProvider(SyncMenuProvider(), this, Lifecycle.State.STARTED)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        adapter = RimeSyncAdapter()
        val ctx = requireContext()
        val rv = ctx.recyclerView {
            adapter = this@RimeSyncFragment.adapter
            layoutManager = verticalLayoutManager()
            // The FAB overlaps the last row. This mirrors
            // `applyNavBarInsetsBottomPadding` but adds room for the button, so
            // the final entry can still be scrolled clear of it.
            clipToPadding = false
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                view.setPadding(0, 0, 0, nav + ctx.dp(88))
                insets
            }
        }
        fab = FloatingActionButton(ctx).apply {
            setImageResource(R.drawable.ic_baseline_sync_24)
            contentDescription = getString(R.string.rime_sync_start)
            setOnClickListener {
                if (selectionMode) {
                    if (selected.isEmpty()) {
                        ctx.toast(R.string.rime_sync_selection_empty)
                    } else {
                        RimeSyncManager.sync(selected.toSet())
                        exitSelection()
                    }
                } else {
                    RimeSyncManager.sync()
                }
            }
        }
        val root = ctx.constraintLayout {
            add(rv, lParams(matchParent, matchParent) {
                topOfParent()
                bottomOfParent()
                startOfParent()
                endOfParent()
            })
            add(fab, lParams(wrapContent, wrapContent) {
                bottomOfParent(ctx.dp(16))
                endOfParent(ctx.dp(16))
            })
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            fab.updateLayoutParams<MarginLayoutParams> { bottomMargin = nav + ctx.dp(16) }
            insets
        }
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        RimeDropManager.refreshState()
        // Opening the page shows the last outcome and offers "import now"; it
        // does not apply anything by itself. Opening a settings screen is not
        // a statement that a waiting delivery is still the newest one, and
        // applying it silently is how a three-hour-old stamp once overwrote a
        // newer table.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                RimeSyncManager.state.collect { render(it) }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                RimeDropManager.state.collect { dropState = it; render(RimeSyncManager.state.value) }
            }
        }
    }

    override fun onDestroy() {
        RimeSyncManager.close()
        super.onDestroy()
    }

    // --------------------------------------------------------------- render

    private fun render(state: RimeSyncUiState) {
        adapter.submit(buildItems(state))
        val actionable = state.plan?.let { actionableCount(it) } ?: 0
        fab.visibility = when {
            state.busy -> View.GONE
            selectionMode -> View.VISIBLE
            actionable > 0 -> View.VISIBLE
            else -> View.GONE
        }
        showMessages(state)
    }

    private fun showMessages(state: RimeSyncUiState) {
        state.error?.takeIf { it != lastError }?.let {
            Snackbar.make(requireView(), it, Snackbar.LENGTH_LONG)
                .setAction(R.string.rime_sync_clear_messages) {
                    RimeSyncManager.clearMessages()
                }
                .show()
        }
        state.notice?.takeIf { it != lastNotice }?.let {
            Snackbar.make(requireView(), it, Snackbar.LENGTH_SHORT)
                .setAction(R.string.rime_sync_clear_messages) {
                    RimeSyncManager.clearMessages()
                }
                .show()
        }
        lastError = state.error
        lastNotice = state.notice
    }

    private fun actionableCount(plan: SyncPlan): Int =
        plan.resolutions.count { it.state != FileState.SYNCED && it.state != FileState.DELETED }

    private fun exitSelection() {
        selectionMode = false
        selected.clear()
        render(RimeSyncManager.state.value)
    }

    // ---------------------------------------------------------------- items

    private fun dropSection(drop: DropUiState): List<SyncItem> {
        val out = ArrayList<SyncItem>()
        out += SyncItem.Section("s_drop", getString(R.string.rime_drop_section))
        out += SyncItem.Row(
            key = "drop_choose",
            icon = R.drawable.ic_rime_sync_folder_24,
            tone = if (drop.configured) Tone.Ok else Tone.Info,
            title = getString(
                if (drop.configured) R.string.rime_drop_change else R.string.rime_drop_choose
            ),
            summary = if (drop.configured) {
                DropPrefs.treeUri?.lastPathSegment ?: getString(R.string.rime_drop_none)
            } else {
                getString(R.string.rime_drop_summary)
            },
            chevron = true,
            onClick = { pickDropTree.launch(null) },
        )
        if (drop.configured) {
            out += SyncItem.Toggle(
                key = "drop_auto",
                icon = R.drawable.ic_rime_sync_refresh_24,
                title = getString(R.string.rime_drop_auto),
                summary = getString(R.string.rime_drop_auto_summary),
                checked = DropPrefs.enabled,
                onCheckedChange = { DropPrefs.enabled = it },
            )
            out += SyncItem.Row(
                key = "drop_import",
                icon = R.drawable.ic_baseline_sync_24,
                tone = Tone.Info,
                title = if (drop.checking) getString(R.string.rime_drop_checking)
                else getString(R.string.rime_drop_import_now),
                enabled = !drop.checking,
                onClick = { RimeDropManager.importNow(force = true) },
            )
            val message = when (drop.lastStatus) {
                DropResult.Status.APPLIED -> getString(R.string.rime_drop_applied)
                DropResult.Status.DEPLOY_UNCONFIRMED ->
                    getString(R.string.rime_drop_deploy_unconfirmed)
                DropResult.Status.REJECTED ->
                    getString(R.string.rime_drop_rejected, drop.lastMessage.orEmpty())
                null -> null
            }
            if (message != null) {
                val tone = when (drop.lastStatus) {
                    DropResult.Status.APPLIED -> Tone.Ok
                    DropResult.Status.DEPLOY_UNCONFIRMED -> Tone.Warn
                    else -> Tone.Muted
                }
                out += SyncItem.Note("n_drop_result", message, tone)
                if (drop.lastFinishedAt > 0) {
                    out += SyncItem.Note(
                        "n_drop_time",
                        getString(
                            R.string.rime_drop_last,
                            formatDateTime(drop.lastFinishedAt),
                        ),
                        Tone.Muted,
                    )
                }
            }
            out += SyncItem.Row(
                key = "drop_forget",
                icon = R.drawable.ic_baseline_delete_24,
                tone = Tone.Muted,
                title = getString(R.string.rime_drop_forget),
                onClick = {
                    RimeDropManager.setTree(null)
                    DropPrefs.clear()
                },
            )
        }
        return out
    }

    private fun buildItems(state: RimeSyncUiState): List<SyncItem> {
        val out = ArrayList<SyncItem>()
        if (state.loading) {
            out += SyncItem.Note("n_loading", getString(R.string.rime_sync_loading))
            return out
        }
        state.setupError?.let {
            out += SyncItem.Note("n_error", it, Tone.Danger)
            return out
        }
        if (!state.hasGroup) {
            out += SyncItem.Section("s_group", getString(R.string.rime_sync_group_section))
            out += SyncItem.Note("n_no_group", getString(R.string.rime_sync_no_group_body))
            when {
                state.busy -> {
                    out += SyncItem.Note(
                        "n_setup_progress",
                        state.progress ?: getString(R.string.rime_sync_create_group_running),
                    )
                }
                state.error != null -> {
                    out += SyncItem.Note("n_setup_error", state.error, Tone.Danger)
                    val recovery = buildList {
                        if (state.errorDiagnostic != null) {
                            add(getString(R.string.rime_sync_copy_diagnostic) to {
                                copyDiagnostic(state.errorDiagnostic)
                            })
                        }
                        if (state.retryCreateGroupAvailable) {
                            add(getString(R.string.rime_sync_retry_create_group) to {
                                RimeSyncManager.createGroup()
                            })
                        }
                    }
                    if (recovery.isNotEmpty()) {
                        out += SyncItem.Actions("a_setup_recovery", recovery)
                    }
                    if (state.errorDiagnostic == null) {
                        out += SyncItem.Actions(
                            "a_setup_recover",
                            listOf(
                                getString(R.string.rime_sync_create_group) to {
                                    RimeSyncManager.createGroup()
                                },
                                getString(R.string.rime_sync_join_group) to {
                                    showJoinDialog(state)
                                },
                            ),
                        )
                    } else {
                        out += SyncItem.Actions(
                            "a_setup_join",
                            listOf(getString(R.string.rime_sync_join_group) to {
                                showJoinDialog(state)
                            }),
                        )
                    }
                }
                else -> {
                    out += SyncItem.Actions(
                        "a_setup",
                        listOf(
                            getString(R.string.rime_sync_create_group) to {
                                RimeSyncManager.createGroup()
                            },
                            getString(R.string.rime_sync_join_group) to {
                                showJoinDialog(state)
                            },
                        ),
                    )
                }
            }
            return out
        }

        out += SyncItem.Section("s_group", getString(R.string.rime_sync_group_section))
        out += SyncItem.Row(
            key = "group_id",
            icon = R.drawable.ic_rime_sync_key_24,
            title = state.groupId.orEmpty(),
            summary = getString(R.string.rime_sync_group_id_summary),
            trailingIcon = R.drawable.ic_baseline_content_copy_24,
            onClick = { copyToClipboard(state.groupId.orEmpty()) },
        )
        out += SyncItem.Row(
            key = "device_name",
            icon = R.drawable.ic_rime_sync_devices_24,
            title = state.deviceName,
            summary = getString(R.string.rime_sync_device_name_summary),
            chevron = true,
            onClick = { showRenameDialog(state) },
        )
        out += SyncItem.Toggle(
            key = "auto_deploy",
            icon = R.drawable.ic_rime_sync_refresh_24,
            title = getString(R.string.rime_sync_auto_deploy),
            summary = getString(R.string.rime_sync_auto_deploy_summary),
            checked = state.autoDeploy,
            onCheckedChange = RimeSyncManager::setAutoDeploy,
        )
        out += SyncItem.Row(
            key = "deploy_now",
            icon = R.drawable.ic_baseline_settings_backup_restore_24,
            title = getString(R.string.rime_sync_deploy_now),
            summary = state.deploy?.let { describeDeploy(it) },
            enabled = !state.busy,
            onClick = { RimeSyncManager.deploy() },
        )

        out += SyncItem.Section(
            key = "s_peers",
            title = getString(R.string.rime_sync_peers_section),
            trailing = state.peers.takeIf { it.isNotEmpty() }?.size?.toString(),
        )
        if (state.peers.isEmpty()) {
            out += SyncItem.Note("n_no_peer", getString(R.string.rime_sync_peers_empty))
        } else {
            state.peers.forEach { out += peerRow(state, it) }
        }
        val pairing = state.pairingCode
        out += SyncItem.Row(
            key = "add_device",
            icon = R.drawable.ic_baseline_plus_24,
            tone = if (pairing != null) Tone.Warn else Tone.Neutral,
            title = getString(R.string.rime_sync_add_device),
            summary = if (pairing != null) {
                getString(R.string.rime_sync_pairing_code, pairing)
            } else {
                getString(R.string.rime_sync_show_code)
            },
            trailing = if (pairing != null) getString(R.string.rime_sync_pairing_cancel) else null,
            onClick = {
                if (pairing != null) RimeSyncManager.cancelPairing()
                else RimeSyncManager.armPairing()
            },
        )
        if (pairing != null) {
            val minutes = ((state.pairingExpiresAt - System.currentTimeMillis()) / 60_000L)
                .coerceAtLeast(1L)
            out += SyncItem.Note(
                "n_pairing_hint",
                getString(R.string.rime_sync_pairing_hint, minutes),
                Tone.Warn,
            )
        }
        out += SyncItem.Row(
            key = "rescan",
            icon = R.drawable.ic_baseline_search_24,
            title = getString(R.string.rime_sync_rescan),
            enabled = !state.busy,
            onClick = { RimeSyncManager.rescan() },
        )
        out += SyncItem.Row(
            key = "join",
            icon = R.drawable.ic_rime_sync_key_24,
            title = getString(R.string.rime_sync_join_group),
            enabled = !state.busy,
            onClick = { showJoinDialog(state) },
        )

        val progress = state.progress
        if (progress != null) {
            out += SyncItem.Row(
                key = "progress",
                icon = R.drawable.ic_rime_sync_refresh_24,
                tone = Tone.Info,
                title = progress,
                enabled = false,
            )
        }

        val plan = state.plan
        out += SyncItem.Section(
            key = "s_files",
            title = getString(R.string.rime_sync_files_section),
            trailing = filesSectionTrailing(state, plan),
        )
        if (plan == null) {
            out += SyncItem.Note("n_preview", getString(R.string.rime_sync_preview_hint))
        } else if (!state.scanComplete) {
            out += SyncItem.Note("n_scan", getString(R.string.rime_sync_scan_incomplete), Tone.Warn)
        }
        if (selectionMode) {
            out += SyncItem.Note(
                "n_selection",
                getString(R.string.rime_sync_selection_count, selected.size),
                Tone.Info,
            )
            out += SyncItem.Actions(
                "a_selection",
                listOf(
                    getString(R.string.rime_sync_selection_clear) to { exitSelection() },
                    getString(R.string.rime_sync_start) to {
                        RimeSyncManager.sync(selected.toSet())
                        exitSelection()
                    },
                ),
            )
        }

        val tree = RimeSyncTree.flatten(
            resolutions = plan?.resolutions.orEmpty(),
            localPaths = state.localFiles.keys,
            expanded = expandedFolders(state, plan),
        )
        if (tree.isEmpty() && plan != null) {
            out += SyncItem.Note("n_empty", getString(R.string.rime_sync_files_empty))
        }
        tree.forEach { line ->
            out += when (line) {
                is TreeLine.Folder -> folderRow(line)
                is TreeLine.File -> fileRow(line, state)
            }
        }

        if (state.excluded.isNotEmpty()) {
            out += SyncItem.Row(
                key = "excluded",
                icon = R.drawable.ic_rime_sync_cloud_off_24,
                tone = Tone.Muted,
                title = getString(R.string.rime_sync_files_excluded_count, state.excluded.size),
                summary = state.excluded.take(6).joinToString("\n"),
            )
        }

        out += dropSection(dropState)

        out += SyncItem.Section("s_build", getString(R.string.rime_sync_build_section))
        out += SyncItem.Note(
            "n_build",
            getString(
                R.string.rime_sync_build_info,
                BuildConfig.BUILD_GIT_HASH,
                formatDateTime(BuildConfig.BUILD_TIME),
            ),
            Tone.Muted,
        )

        out += SyncItem.Section("s_history", getString(R.string.rime_sync_history_section))
        val report = state.lastReport
        if (report == null) {
            out += SyncItem.Note("n_history", getString(R.string.rime_sync_history_none))
        } else {
            if (report.previewed) {
                out += SyncItem.Note(
                    "n_history_preview",
                    getString(R.string.rime_sync_history_preview),
                )
            }
            out += SyncItem.Row(
                key = "history_applied",
                icon = R.drawable.ic_baseline_check_24,
                tone = Tone.Ok,
                title = getString(R.string.rime_sync_history_applied, report.applied.size),
                summary = report.peerDeviceName,
            )
            if (report.skipped.isNotEmpty()) {
                out += SyncItem.Row(
                    key = "history_skipped",
                    icon = R.drawable.ic_baseline_info_24,
                    tone = Tone.Muted,
                    title = getString(R.string.rime_sync_history_skipped, report.skipped.size),
                    summary = report.skipped.take(6).joinToString("\n"),
                )
            }
            if (report.errors.isNotEmpty()) {
                out += SyncItem.Row(
                    key = "history_errors",
                    icon = R.drawable.ic_rime_sync_warning_24,
                    tone = Tone.Danger,
                    title = getString(R.string.rime_sync_history_errors, report.errors.size),
                    summary = report.errors.take(6).joinToString("\n"),
                )
            }
        }
        return out
    }

    private fun describeDeploy(outcome: RimeDeployer.Outcome): String = when (outcome) {
        is RimeDeployer.Outcome.Confirmed -> getString(R.string.rime_sync_deploy_confirmed)
        is RimeDeployer.Outcome.Unconfirmed -> getString(R.string.rime_sync_deploy_unconfirmed)
        is RimeDeployer.Outcome.Unavailable -> getString(R.string.rime_sync_deploy_unavailable)
    }

    private fun filesSectionTrailing(state: RimeSyncUiState, plan: SyncPlan?): String? {
        if (plan == null) {
            return state.localFiles.size.takeIf { it > 0 }
                ?.let { getString(R.string.rime_sync_files_count, it) }
        }
        val actionable = actionableCount(plan)
        val conflicts = plan.conflicts.size
        return when {
            conflicts > 0 -> "$actionable · ${getString(R.string.rime_sync_state_conflict)} $conflicts"
            actionable > 0 -> getString(R.string.rime_sync_files_count, actionable)
            else -> getString(R.string.rime_sync_state_synced)
        }
    }

    /** Every folder that exists on either side, minus the collapsed ones. */
    private fun expandedFolders(state: RimeSyncUiState, plan: SyncPlan?): Set<String> {
        val all = HashSet<String>()
        fun collect(path: String) {
            var p = path
            while (true) {
                val idx = p.lastIndexOf('/')
                if (idx <= 0) return
                p = p.substring(0, idx)
                all += p
            }
        }
        plan?.resolutions?.forEach { collect(it.path) }
        state.localFiles.keys.forEach(::collect)
        return all.filterTo(HashSet()) { it !in collapsed }
    }

    private fun folderRow(line: TreeLine.Folder): SyncItem {
        val state = line.state
        val summary = if (state == null) {
            getString(R.string.rime_sync_files_count, line.fileCount)
        } else {
            "${getString(R.string.rime_sync_files_count, line.fileCount)} · ${
                getString(state.labelRes())
            }"
        }
        return SyncItem.Row(
            key = "d:${line.path}",
            icon = R.drawable.ic_rime_sync_folder_24,
            tone = state?.tone() ?: Tone.Neutral,
            title = line.name,
            summary = summary,
            chevron = true,
            depth = line.depth,
            dot = state != null,
            onClick = {
                if (line.path in collapsed) collapsed -= line.path else collapsed += line.path
                render(RimeSyncManager.state.value)
            },
        )
    }

    private fun fileRow(line: TreeLine.File, state: RimeSyncUiState): SyncItem {
        val resolution = line.resolution
        val tone = resolution?.state?.tone() ?: Tone.Neutral
        val label = resolution?.state?.let { getString(it.labelRes()) }
            ?: getString(R.string.rime_sync_state_unknown)
        val record = state.localFiles[line.path]
        val summary = buildString {
            append(label)
            if (record != null) append(" · ").append(formatSize(record.size))
            if (state.decisions.containsKey(line.path)) {
                append(" · ").append(getString(R.string.rime_sync_decision_manual))
            }
        }
        val isSelected = line.path in selected
        return SyncItem.Row(
            key = "f:${line.path}",
            icon = R.drawable.ic_rime_sync_file_24,
            tone = tone,
            title = line.name,
            summary = summary,
            trailing = conflictBadge(resolution),
            depth = line.depth,
            dot = true,
            radio = if (selectionMode) isSelected else null,
            onClick = {
                if (selectionMode) {
                    if (isSelected) selected -= line.path else selected += line.path
                    render(RimeSyncManager.state.value)
                } else {
                    navigateWithAnim(SettingsRoute.RimeSyncDetail(line.path))
                }
            },
            onLongClick = {
                selectionMode = true
                selected += line.path
                render(RimeSyncManager.state.value)
            },
        )
    }

    private fun conflictBadge(resolution: FileResolution?): String? = when (resolution?.state) {
        FileState.CONFLICT, FileState.DELETE_CONFLICT ->
            getString(R.string.rime_sync_state_conflict)
        else -> null
    }

    private fun peerRow(state: RimeSyncUiState, peer: PeerView): SyncItem {
        val active = state.activePeer?.deviceId == peer.deviceId
        val summary = buildString {
            append(
                if (peer.online) getString(R.string.rime_sync_peer_online)
                else getString(R.string.rime_sync_peer_offline)
            )
            if (!peer.online && peer.lastSeen > 0) {
                append(" · ")
                append(getString(R.string.rime_sync_peer_last_seen, formatDateTime(peer.lastSeen)))
            }
            peer.address?.let { append(" · ").append(it) }
        }
        return SyncItem.Row(
            key = "peer:${peer.deviceId}",
            icon = R.drawable.ic_rime_sync_devices_24,
            tone = if (peer.online) Tone.Ok else Tone.Muted,
            title = peer.name,
            summary = summary,
            trailing = when {
                active -> getString(R.string.rime_sync_peer_active)
                peer.online -> getString(R.string.rime_sync_peer_use)
                else -> null
            },
            dot = true,
            enabled = !state.busy,
            onClick = {
                if (peer.online) RimeSyncManager.preview(peer)
                else requireContext().toast(R.string.rime_sync_peer_offline)
            },
        )
    }

    // -------------------------------------------------------------- dialogs

    private fun showRenameDialog(state: RimeSyncUiState) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(state.deviceName)
            setSelection(text.length)
            hint = getString(R.string.rime_sync_device_name)
        }
        val container = FrameLayout(ctx).apply {
            setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), 0)
            addView(input, FrameLayout.LayoutParams(matchParent, wrapContent))
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.rime_sync_rename)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                RimeSyncManager.renameDevice(input.text.toString())
            }
            .show()
    }

    private fun showJoinDialog(state: RimeSyncUiState) {
        val ctx = requireContext()
        val online = state.peers.filter { it.online }
        val host = EditText(ctx).apply {
            hint = getString(R.string.rime_sync_join_host_hint)
            setText(online.firstOrNull()?.host.orEmpty())
        }
        val port = EditText(ctx).apply {
            hint = getString(R.string.rime_sync_join_port)
            setText(String.format(Locale.ROOT, "%d", online.firstOrNull()?.port?.takeIf { it > 0 } ?: 0))
        }
        val groupId = EditText(ctx).apply {
            hint = getString(R.string.rime_sync_join_id_hint)
        }
        val code = EditText(ctx).apply {
            hint = getString(R.string.rime_sync_join_code_hint)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), 0)
            listOf(host, port, groupId, code).forEachIndexed { i, field ->
                addView(field, LinearLayout.LayoutParams(-1, -2).apply {
                    if (i > 0) topMargin = ctx.dp(4)
                })
            }
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.rime_sync_join_title)
            .setView(form)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.rime_sync_join_confirm) { _, _ ->
                val id = groupId.text.toString().trim()
                if (id.isEmpty() || code.text.toString().trim().length != 6) {
                    ctx.toast(R.string.rime_sync_join_id_hint)
                } else {
                    RimeSyncManager.joinGroup(
                        peer = online.firstOrNull(),
                        host = host.text.toString().trim(),
                        port = port.text.toString().trim().toIntOrNull() ?: 0,
                        groupId = id,
                        code = code.text.toString().trim(),
                    )
                }
            }
            .show()
    }

    private fun copyToClipboard(text: String) {
        val ctx = requireContext()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("rime-sync-id", text))
        ctx.toast(R.string.rime_sync_copied)
    }

    private fun copyDiagnostic(text: String) {
        val ctx = requireContext()
        try {
            val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("rime-sync-diagnostic", text))
            ctx.toast(R.string.rime_sync_diagnostic_copied)
        } catch (_: Exception) {
            val selectable = TextView(ctx).apply {
                this.text = text
                setTextIsSelectable(true)
                typeface = Typeface.MONOSPACE
                setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(12))
            }
            val content = ScrollView(ctx).apply {
                addView(selectable)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (ctx.resources.displayMetrics.heightPixels * 0.55f).toInt(),
                )
            }
            AlertDialog.Builder(ctx)
                .setTitle(R.string.rime_sync_diagnostic_copy_failed)
                .setView(content)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
    }

    // ----------------------------------------------------------------- menu

    private inner class SyncMenuProvider : MenuProvider {

        override fun onCreateMenu(menu: Menu, menuInflater: android.view.MenuInflater) {
            if (selectionMode) {
                menu.item(
                    R.string.rime_sync_selection_clear,
                    R.drawable.ic_baseline_check_24,
                    requireContext().styledColor(android.R.attr.colorControlNormal),
                ) { exitSelection() }
                return
            }
            menu.item(
                R.string.rime_sync_rescan,
                R.drawable.ic_baseline_search_24,
                requireContext().styledColor(android.R.attr.colorControlNormal),
            ) { RimeSyncManager.rescan() }
            menu.item(
                R.string.rime_sync_preview,
                R.drawable.ic_rime_sync_refresh_24,
                requireContext().styledColor(android.R.attr.colorControlNormal),
            ) {
                val state = RimeSyncManager.state.value
                val peer = state.activePeer ?: state.peers.firstOrNull { it.online }
                if (peer != null) RimeSyncManager.preview(peer)
                else requireContext().toast(R.string.rime_sync_peers_empty)
            }
            menu.item(
                R.string.rime_sync_deploy_now,
                R.drawable.ic_baseline_settings_backup_restore_24,
                requireContext().styledColor(android.R.attr.colorControlNormal),
            ) { RimeSyncManager.deploy() }
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
    }
}
