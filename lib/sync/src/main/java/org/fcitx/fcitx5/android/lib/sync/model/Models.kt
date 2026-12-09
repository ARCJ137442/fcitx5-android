/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.model

import kotlinx.serialization.Serializable

/**
 * A file as seen by one device at scan time.
 *
 * [path] is always relative to the sync root, uses `/` as separator and never
 * starts with one. Absolute paths, `..` segments, control characters and
 * backslashes are rejected by [org.fcitx.fcitx5.android.lib.sync.scan.PathGuard]
 * before a snapshot is ever created.
 */
@Serializable
data class FileRecord(
    val sha256: String,
    val size: Long,
    /** Wall clock millis, as reported by the filesystem. */
    val mtime: Long,
)

/**
 * The version a device believes the whole group last agreed on for one path.
 *
 * This is the record that makes offline divergence detectable: without it an
 * edit made while another device advanced the baseline looks exactly like a
 * fresh edit and would silently win by mtime. It is only advanced after a
 * round in which this device actually took part, so a device that was offline
 * keeps its old baseline and its later edit is treated as a fork.
 *
 * [sha256], [size] and [mtime] describe the agreed content at [agreedAt]. When
 * [deleted] is true they describe the content that the group agreed to delete.
 */
@Serializable
data class BaselineEntry(
    val sha256: String,
    val size: Long,
    val mtime: Long,
    val agreedAt: Long,
    val deleted: Boolean = false,
) {
    init {
        require(sha256.isNotEmpty()) { "baseline sha256 must not be empty" }
    }
}

/** A file this device deleted, remembered so deletion is never mistaken for "never existed". */
@Serializable
data class Tombstone(
    val deletedAt: Long,
    /** Hash of the last content this device saw before deleting. */
    val lastSha256: String,
)

/** What one device reports about its view of the world for a single round. */
@Serializable
data class DeviceManifest(
    val deviceId: String,
    val deviceName: String,
    /** Files that currently exist on this device. */
    val files: Map<String, FileRecord> = emptyMap(),
    /** Files this device deleted and has not resurrected. */
    val tombstones: Map<String, Tombstone> = emptyMap(),
    /** Baseline this device currently holds, including deleted baselines. */
    val baseline: Map<String, BaselineEntry> = emptyMap(),
    val generatedAt: Long = 0,
)

@Serializable
data class PeerRecord(
    val deviceId: String,
    val name: String,
    val lastSeen: Long,
    val lastAddress: String? = null,
)

/** Previous and proposed baseline for one path in an unacknowledged round. */
@Serializable
data class PendingBaselineChange(
    val previous: BaselineEntry?,
    val committed: BaselineEntry?,
)

/**
 * Durable recovery record for the last participant-side baseline commit.
 * A later manifest tells the participant whether the coordinator persisted
 * the matching baseline before its final acknowledgement was lost.
 */
@Serializable
data class PendingRoundCommit(
    val roundId: String,
    val paths: Map<String, PendingBaselineChange>,
)

/** Everything persisted on disk in `state.json`. */
@Serializable
data class SyncState(
    // No default on purpose: a file without `schema` is not automatically
    // schema 1, and StateStore must be able to reject it explicitly.
    val schema: Int,
    val groupId: String? = null,
    val deviceId: String,
    val deviceName: String,
    /** Group baseline as this device last confirmed it. */
    val baseline: Map<String, BaselineEntry> = emptyMap(),
    /** Last local scan. Kept so deletions made outside the sync UI are noticed. */
    val local: Map<String, FileRecord> = emptyMap(),
    /** Deletions originating on this device and not yet resolved group-wide. */
    val tombstones: Map<String, Tombstone> = emptyMap(),
    val peers: Map<String, PeerRecord> = emptyMap(),
    val pendingCommit: PendingRoundCommit? = null,
    ) {
    companion object {
        const val SCHEMA_VERSION = 1

        fun new(
            deviceId: String,
            deviceName: String,
            groupId: String? = null,
        ): SyncState = SyncState(
            schema = SCHEMA_VERSION,
            groupId = groupId,
            deviceId = deviceId,
            deviceName = deviceName,
        )
    }
}
