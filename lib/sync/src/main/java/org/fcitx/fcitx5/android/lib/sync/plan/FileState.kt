/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.plan

import org.fcitx.fcitx5.android.lib.sync.model.BaselineEntry
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone

/** File-level state shown in the tree. */
enum class FileState {
    /** Every participant has the same content and no one has local changes. */
    SYNCED,

    /** A clear winner exists; at least one device needs to receive it. */
    PENDING,

    /** The file exists on some devices and has never existed on others. */
    MISSING,

    /** Two or more divergent edits. May still have a default by newest mtime. */
    CONFLICT,

    /** Someone deleted the file; the other devices still hold exactly the deleted version. */
    DELETE_PENDING,

    /** Someone deleted the file while another device has a newer version. */
    DELETE_CONFLICT,

    /** Every participant has a tombstone (or never had the file). */
    DELETED,
}

/** One device's state within a file resolution. */
enum class DeviceFileStatus {
    IN_SYNC,
    /** Holds an older agreed version, no local change. */
    BEHIND,
    /** Holds a locally changed version. */
    MODIFIED,
    /** Never had this file. */
    ABSENT,
    /** Already has a tombstone for this file. */
    DELETED,
    /** Holds a live version that the current delete decision would remove. */
    TO_BE_DELETED,
}

/** One distinct content version, possibly held by several devices. */
data class VersionCandidate(
    val sha256: String,
    val size: Long,
    /** Newest mtime among devices holding this content. */
    val mtime: Long,
    val deviceIds: List<String>,
    val deviceNames: List<String>,
)

data class DeviceFileState(
    val deviceId: String,
    val deviceName: String,
    val status: DeviceFileStatus,
    val record: FileRecord?,
    val tombstone: Tombstone?,
    val baseline: BaselineEntry?,
    /** True when this device must receive [FileResolution.winner]. */
    val needsContent: Boolean = false,
    /** True when this device must delete its copy (after backing it up). */
    val needsDelete: Boolean = false,
)

/** What a delete decision would do, if the user confirms it. */
data class DeleteDecision(
    val deletedBy: List<String>,
    val lastSha256: String,
    /** Live devices whose copy would be removed (after being moved to trash). */
    val survivors: List<String>,
)

data class FileResolution(
    val path: String,
    val state: FileState,
    /** Content to converge on, when [state] is not a deletion. */
    val winner: VersionCandidate?,
    /** Present when the state is a deletion. */
    val delete: DeleteDecision?,
    val devices: List<DeviceFileState>,
    val candidates: List<VersionCandidate> = emptyList(),
    /**
     * True when the engine must stop and ask the user: a delete needs
     * confirmation, or two versions are within the tie window so there is no
     * defensible default.
     */
    val needsUserChoice: Boolean = false,
    val reason: String = "",
)

data class SyncPlan(
    val resolutions: List<FileResolution>,
) {
    val conflicts: List<FileResolution>
        get() = resolutions.filter {
            it.state == FileState.CONFLICT || it.state == FileState.DELETE_CONFLICT
        }

    val needsSync: List<FileResolution>
        get() = resolutions.filter {
            it.state != FileState.SYNCED && it.state != FileState.DELETED
        }

    fun byPath(path: String): FileResolution? = resolutions.firstOrNull { it.path == path }
}
