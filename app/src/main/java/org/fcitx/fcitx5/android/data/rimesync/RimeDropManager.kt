/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.lib.sync.drop.DropApplier
import org.fcitx.fcitx5.android.lib.sync.drop.DropNoOp
import org.fcitx.fcitx5.android.lib.sync.drop.DropReader
import org.fcitx.fcitx5.android.lib.sync.drop.DropResult
import org.fcitx.fcitx5.android.lib.sync.drop.DropSource
import org.fcitx.fcitx5.android.lib.sync.drop.DropStamp
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File

/** What the settings page shows about the drop directory. */
data class DropUiState(
    val configured: Boolean = false,
    val checking: Boolean = false,
    val lastRequestId: String? = null,
    val lastStatus: DropResult.Status? = null,
    val lastMessage: String? = null,
    val lastFinishedAt: Long = 0,
)

/**
 * Imports a dictionary delivery that was left in a directory the app can read.
 *
 * This is the part that removes rish from the loop: the writer (Termux) only
 * has to write files it is allowed to write, and the app — which owns the Rime
 * directory — does the copy and the rebuild. There is no shell, no Shizuku,
 * and nothing to re-start after a reboot.
 *
 * A delivery is applied at most once per `requestId`, and only after every
 * file matches the stamp. Anything ambiguous is reported instead of guessed.
 */
object RimeDropManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(DropUiState(configured = DropPrefs.treeUri != null))

    /**
     * Guards one attempt at a time.
     *
     * A boolean "is one running" check is not enough here: the import can now be
     * started from the input method, from process start and from the settings
     * page, which can all fire within the same few milliseconds. Two overlapping
     * attempts would back up the same old file twice and race on the stamp.
     */
    private val lock = Mutex()

    val state: StateFlow<DropUiState> = _state.asStateFlow()

    fun refreshState() {
        _state.value = _state.value.copy(configured = DropPrefs.treeUri != null)
        val stored = DropPrefs.lastResult?.let(DropResult::decode)
        if (stored != null) {
            _state.value = _state.value.copy(
                lastRequestId = stored.requestId,
                lastStatus = stored.status,
                lastMessage = stored.message,
                lastFinishedAt = stored.finishedAt,
            )
        }
    }

    fun setTree(treeUri: android.net.Uri?) {
        DropPrefs.treeUri = treeUri
        refreshState()
    }

    /**
     * Applies a delivery when someone explicitly asks for it.
     *
     * Called from the `RIME_DROP_READY` broadcast, from the settings page, and
     * from "import now". **Deliberately not called on process start.**
     *
     * That used to happen, and it caused a real regression: a stamp written at
     * 15:14 sat unapplied for three hours, then the app started at 18:20 and
     * silently applied it over a newer table that another path had just
     * written. Starting a process says nothing about whether a waiting
     * delivery is still the newest thing the user wants — only the writer
     * knows that, which is why the writer has to say so.
     *
     * @param quiet when there is nothing to do, leave no trace at all.
     */
    fun importIfNew(quiet: Boolean = true) {
        importNow(force = false, onlyIfNew = true, quiet = quiet)
    }

    /**
     * One import attempt.
     *
     * @param force apply even when this `requestId` was already applied. Used by
     *   the "import again" action, never by the automatic path.
     * @param onlyIfNew return without touching the files when the stamp carries
     *   the requestId that was already applied. Used by the background check so
     *   a frequent caller never re-reads both dictionaries.
     * @param quiet do not publish a result for "nothing new". Implied by
     *   [onlyIfNew]; kept separate because a manual re-import of an already
     *   applied delivery should still answer.
     */
    fun importNow(
        force: Boolean = false,
        onlyIfNew: Boolean = false,
        quiet: Boolean = false,
    ) {
        val source = DropPrefs.source()
        if (source == null) {
            _state.value = _state.value.copy(
                configured = false,
                lastMessage = "尚未选择投递目录",
            )
            return
        }
        val rimeDir = runCatching { RimeSyncPaths.rimeDir }.getOrElse {
            _state.value = _state.value.copy(lastMessage = it.localizedMessage)
            return
        }
        val backupDir = File(rimeDir.parentFile, "rime-drop-backup")
        scope.launch {
            if (!lock.tryLock()) return@launch
            try {
                _state.value = _state.value.copy(checking = true)
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { attempt(source, rimeDir, backupDir, force, onlyIfNew) }
                }
                outcome.onFailure { e ->
                    Timber.w(e, "rime-drop: import failed")
                    _state.value = _state.value.copy(
                        checking = false,
                        lastMessage = e.localizedMessage ?: "导入失败",
                    )
                }.onSuccess { result ->
                    if (result == null) {
                        // Nothing new; leave the shown status untouched.
                        _state.value = _state.value.copy(checking = false)
                        return@onSuccess
                    }
                    // An automatic check that found nothing new must not
                    // overwrite the last real outcome.
                    if (quiet && result.status == DropResult.Status.REJECTED) {
                        _state.value = _state.value.copy(checking = false)
                        return@onSuccess
                    }
                    _state.value = _state.value.copy(
                        checking = false,
                        configured = true,
                        lastRequestId = result.requestId,
                        lastStatus = result.status,
                        lastMessage = result.message,
                        lastFinishedAt = result.finishedAt,
                    )
                    publishResult(result)
                    announce(result)
                }
            } finally {
                lock.unlock()
            }
        }
    }

    /** Null means "this delivery was already applied; nothing to report". */
    private suspend fun attempt(
        source: DropSource,
        rimeDir: File,
        backupDir: File,
        force: Boolean,
        onlyIfNew: Boolean,
    ): DropResult? {
        when (val reading = DropReader.read(source)) {
            DropReader.Reading.Absent ->
                return DropResult(
                    requestId = "",
                    status = DropResult.Status.REJECTED,
                    message = "投递目录里没有 stamp.json",
                )

            is DropReader.Reading.Invalid ->
                return DropResult(
                    requestId = "",
                    status = DropResult.Status.REJECTED,
                    message = reading.reason,
                )

            is DropReader.Reading.Ready -> {
                val stamp = reading.stamp
                if (!force && stamp.requestId == DropPrefs.lastAppliedRequest) {
                    if (onlyIfNew) return null
                    return DropResult(
                        requestId = stamp.requestId,
                        status = DropResult.Status.REJECTED,
                        message = "这一批已经导入过，未重复执行",
                    )
                }
                // Already what is on disk: rewriting would replace identical
                // bytes, so the deploy it triggers is the only effect. Skipped
                // even when forced — "force" means "do not skip because this
                // request was applied before", not "rewrite identical bytes".
                if (DropNoOp.matches(rimeDir, stamp)) {
                    DropPrefs.lastAppliedRequest = stamp.requestId
                    if (stamp.writtenAt > 0) DropPrefs.appliedWatermark = stamp.writtenAt
                    return DropResult(
                        requestId = stamp.requestId,
                        status = DropResult.Status.APPLIED,
                        files = stamp.files.mapValues { (_, meta) ->
                            DropResult.FileOutcome(written = false, sha256 = meta.sha256)
                        },
                        message = "内容与设备一致，未重写",
                    )
                }
                // A fresh install (or cleared data) loses `lastAppliedRequest`
                // while the drop directory keeps its last delivery. Without a
                // second guard the first launch after installing would re-apply
                // a stamp that may be days old, silently reverting the table —
                // which is exactly the "installing the app rolled my
                // dictionaries back" report. `writtenAt` is stamped by the
                // writer, so an unspecified one is not a reason to refuse; it
                // only makes the delivery ineligible for the unattended path.
                if (onlyIfNew) {
                    val watermark = DropPrefs.appliedWatermark
                    if (stamp.writtenAt > 0 && stamp.writtenAt <= watermark) {
                        Timber.i("rime-drop: skipping stale delivery ${stamp.requestId}")
                        return null
                    }
                }
                val applied = DropApplier(rimeDir, backupDir).apply(
                    stamp = stamp,
                    files = reading.files,
                )
                return when (applied) {
                    is DropApplier.Applied.Partial ->
                        DropResult(
                            requestId = stamp.requestId,
                            status = DropResult.Status.REJECTED,
                            files = applied.outcomes,
                            message = applied.reason,
                        )

                    is DropApplier.Applied.Written -> {
                        // The engine only needs a rebuild once the files on
                        // disk are the ones we verified.
                        val deploy = RimeDeployer.deployAndConfirm()
                        DropPrefs.lastAppliedRequest = stamp.requestId
                        if (stamp.writtenAt > 0) DropPrefs.appliedWatermark = stamp.writtenAt
                        when (deploy) {
                            is RimeDeployer.Outcome.Confirmed -> DropResult(
                                requestId = stamp.requestId,
                                status = DropResult.Status.APPLIED,
                                files = applied.outcomes,
                                deploy = DropResult.DeployOutcome(
                                    confirmed = true,
                                    lastBuildTime = deploy.buildTime,
                                ),
                            )

                            is RimeDeployer.Outcome.Unconfirmed -> DropResult(
                                requestId = stamp.requestId,
                                status = DropResult.Status.DEPLOY_UNCONFIRMED,
                                files = applied.outcomes,
                                deploy = DropResult.DeployOutcome(
                                    confirmed = false,
                                    lastBuildTime = deploy.lastBuildTime,
                                    reason = deploy.reason,
                                ),
                            )

                            is RimeDeployer.Outcome.Unavailable -> DropResult(
                                requestId = stamp.requestId,
                                status = DropResult.Status.DEPLOY_UNCONFIRMED,
                                files = applied.outcomes,
                                deploy = DropResult.DeployOutcome(
                                    confirmed = false,
                                    reason = deploy.reason,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    /** Writes `result.json` next to the stamp so the writer can read the outcome. */
    fun publishResult(result: DropResult) {
        val source = DropPrefs.source() as? DropSafSource ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                source.writeResult(result.encode())
                // One line per attempt, in a file a person can open. Without
                // it an import is invisible: no screen, no notification, and
                // the Rime directory is not reachable from a file manager.
                source.appendStatus(statusLine(result))
            }.onFailure { Timber.w(it, "rime-drop: cannot publish result") }
        }
    }

    /**
     * Shows the outcome on screen when there is a screen to show it on.
     *
     * A toast needs a live process with a main looper, which is exactly the
     * case where the user is doing something else and would not otherwise
     * learn that their table changed. Failing to show it is not an error.
     */
    private fun announce(result: DropResult) {
        val text = when (result.status) {
            DropResult.Status.APPLIED -> {
                val deployed = result.deploy?.confirmed == true
                if (deployed) appContext.getString(
                    R.string.rime_drop_toast_applied, result.files.size
                ) else appContext.getString(R.string.rime_drop_toast_unconfirmed)
            }

            DropResult.Status.DEPLOY_UNCONFIRMED ->
                appContext.getString(R.string.rime_drop_toast_unconfirmed)

            DropResult.Status.REJECTED ->
                appContext.getString(R.string.rime_drop_toast_rejected, result.message.orEmpty())
        }
        scope.launch(Dispatchers.Main) {
            runCatching {
                android.widget.Toast.makeText(
                    appContext, text, android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun statusLine(result: DropResult): String {
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
            .format(java.util.Date(result.finishedAt))
        val outcome = when (result.status) {
            DropResult.Status.APPLIED ->
                if (result.deploy?.confirmed == true) "已导入并重建" else "已导入，未确认重建"

            DropResult.Status.DEPLOY_UNCONFIRMED -> "已导入，未确认重建"
            DropResult.Status.REJECTED -> "未导入：${result.message.orEmpty()}"
        }
        val files = result.files.entries.joinToString(", ") { (path, out) ->
            if (out.written) "$path=${out.sha256.take(12)}" else "$path=失败"
        }
        return "$time\t${result.requestId}\t$outcome${if (files.isEmpty()) "" else "\t$files"}"
    }
}