/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.state

import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.SyncState
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone
import org.fcitx.fcitx5.android.lib.sync.scan.Scanner

/**
 * Folds a fresh scan into the persisted state.
 *
 * Deletion is only recorded when the path was present in the previous scan:
 * a file that never existed locally is not a deletion, and a first scan must
 * never tombstone the whole directory. A file that reappears clears its
 * tombstone — the user restored it, and the planner may still surface a
 * delete-vs-modify decision on other devices.
 */
object LocalStateUpdater {

    /**
     * Preferred entry point: [Scanner.ScanResult] carries [Scanner.ScanResult.complete],
     * so a caller cannot accidentally drop the completeness flag and turn an
     * unreadable directory into a batch delete.
     */
    fun apply(state: SyncState, result: Scanner.ScanResult, now: Long): SyncState =
        apply(state, result.files, now, result.complete)

    /**
     * @param complete whether the scan saw every readable path. When false,
     *   disappearances are not deletions: an unreadable directory or an
     *   unmounted volume would otherwise tombstone real files, and a group
     *   delete built on that is unrecoverable.
     */
    fun apply(
        state: SyncState,
        scanned: Map<String, FileRecord>,
        now: Long,
        complete: Boolean,
    ): SyncState {
        val tombstones = LinkedHashMap(state.tombstones)
        for (path in scanned.keys) {
            tombstones.remove(path)
        }
        if (!complete) {
            // Keep the previous local record for paths the scan could not see,
            // so the next complete scan can still detect their deletion.
            val local = LinkedHashMap(state.local)
            local.putAll(scanned)
            return state.copy(local = local, tombstones = tombstones)
        }

        val local = LinkedHashMap(scanned)
        for ((path, previous) in state.local) {
            if (path in scanned) continue
            if (path in tombstones) continue
            // Only a path that this device previously scanned can be proven deleted.
            tombstones[path] = Tombstone(deletedAt = now, lastSha256 = previous.sha256)
        }

        return state.copy(local = local, tombstones = tombstones)
    }
}
