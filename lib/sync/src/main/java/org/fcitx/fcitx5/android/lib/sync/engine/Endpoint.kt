/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.engine

import org.fcitx.fcitx5.android.lib.sync.model.BaselineEntry
import org.fcitx.fcitx5.android.lib.sync.model.DeviceManifest
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.PeerRecord
import org.fcitx.fcitx5.android.lib.sync.model.PendingBaselineChange
import org.fcitx.fcitx5.android.lib.sync.model.PendingRoundCommit
import org.fcitx.fcitx5.android.lib.sync.model.SyncState
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone
import org.fcitx.fcitx5.android.lib.sync.scan.ExcludeRules
import org.fcitx.fcitx5.android.lib.sync.scan.Hashing
import org.fcitx.fcitx5.android.lib.sync.scan.Scanner
import org.fcitx.fcitx5.android.lib.sync.scan.PathGuard
import org.fcitx.fcitx5.android.lib.sync.state.LocalStateUpdater
import org.fcitx.fcitx5.android.lib.sync.state.StateStore
import java.io.File
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One device's sync root plus its persisted state.
 *
 * The engine talks only to this class, so the JVM loopback tests and the
 * Android app exercise the same code: the app passes the real
 * `data/rime` directory, the tests pass a temporary one.
 */
class Endpoint(
    val root: File,
    val metaDir: File,
    private val store: StateStore,
    private val scanRoot: File = root,
    private val allowNonAtomicReplace: Boolean = Applier.defaultNonAtomicReplace(),
    private val excludeRules: ExcludeRules = ExcludeRules.Default,
) {

    private val roundPermit = Semaphore(1, true)

    private var state: SyncState = SyncState.new(
        deviceId = "uninitialised",
        deviceName = "uninitialised",
    )

    val applier: Applier = Applier(
        root = root,
        conflictDir = File(metaDir, "conflicts"),
        trashDir = File(metaDir, "trash"),
        allowNonAtomicReplace = allowNonAtomicReplace,
        excludeRules = excludeRules,
    )

    val current: SyncState get() = state
    val deviceId: String get() = state.deviceId
    val deviceName: String get() = state.deviceName

    sealed interface LoadResult {
        data class Ready(val state: SyncState) : LoadResult
        data object New : LoadResult
        data class Damaged(val reason: String) : LoadResult
    }

    /** Loads `state.json`; a damaged file is quarantined, never overwritten in place. */
    fun load(): LoadResult = when (val loaded = store.load()) {
        is StateStore.StateLoadResult.Loaded -> {
            state = syncableState(loaded.state)
            if (state != loaded.state) save()
            LoadResult.Ready(state)
        }
        StateStore.StateLoadResult.Missing -> LoadResult.New
        is StateStore.StateLoadResult.Corrupt -> {
            store.quarantineCorrupt()
            LoadResult.Damaged(loaded.reason)
        }
    }

    /** Creates or replaces the local identity. Call once when a group is formed or joined. */
    fun adoptIdentity(deviceId: String, deviceName: String, groupId: String?) {
        state = SyncState.new(deviceId, deviceName, groupId)
        save()
    }

    fun rename(deviceName: String) {
        state = state.copy(deviceName = deviceName)
        save()
    }

    /** Points this device at a group without touching the baseline. */
    fun setGroupId(groupId: String) {
        state = state.copy(groupId = groupId)
        save()
    }

    /**
     * Records a device this one has paired with or synced with.
     *
     * The peer list is what the UI shows when discovery finds nothing — the
     * tablet that synced over the home Wi-Fi last week is still a known device,
     * even when it is not on this network right now.
     */
    fun rememberPeer(
        deviceId: String,
        name: String,
        address: String?,
        now: Long = System.currentTimeMillis(),
    ) {
        state = state.copy(
            peers = state.peers + (deviceId to PeerRecord(deviceId, name, now, address)),
        )
        save()
    }

    fun forgetPeer(deviceId: String) {
        if (!state.peers.containsKey(deviceId)) return
        state = state.copy(peers = state.peers - deviceId)
        save()
    }

    fun save() {
        state = syncableState(state)
        metaDir.mkdirs()
        store.save(state, allowNonAtomicFallback = allowNonAtomicReplace)
    }

    /**
     * Scans and folds the result into the state.
     *
     * @param forceRehash default true for a sync round: a writer may keep both
     *   size and mtime, and a stale cached hash would hide a real edit.
     */
    fun scan(forceRehash: Boolean = true): Scanner.ScanResult {
        state = syncableState(state)
        val scanner = Scanner(scanRoot, excludeRules)
        val result = scanner.scan(cache = state.local, forceRehash = forceRehash)
        state = LocalStateUpdater.apply(state, result, now = System.currentTimeMillis())
        return result
    }

    /** What this device reports for a round. */
    fun manifest(generatedAt: Long = System.currentTimeMillis()): DeviceManifest = DeviceManifest(
        deviceId = state.deviceId,
        deviceName = state.deviceName,
        files = state.local.filterKeys(::isSyncablePath),
        tombstones = state.tombstones.filterKeys(::isSyncablePath),
        baseline = state.baseline.filterKeys(::isSyncablePath),
        generatedAt = generatedAt,
    )

    /**
     * Records content received from a peer.
     *
     * @param backupFirst true when the local copy was locally modified, so the
     *   losing version is kept under `conflicts/<roundId>/`.
     */
    fun receiveFile(
        path: String,
        bytes: ByteArray,
        mtime: Long,
        roundId: String,
        backupFirst: Boolean,
        expectedTargetSha256: String? = null,
        verifyExpectedTarget: Boolean = false,
    ): FileRecord {
        applier.write(
            path,
            bytes,
            mtime,
            roundId,
            backupFirst,
            expectedTargetSha256,
            verifyExpectedTarget,
        )
        val record = FileRecord(
            sha256 = Hashing.sha256(bytes),
            size = bytes.size.toLong(),
            mtime = if (mtime > 0) mtime else System.currentTimeMillis(),
        )
        state = state.copy(
            local = state.local + (path to record),
            tombstones = state.tombstones - path,
        )
        return record
    }

    /** Removes a file on the user's instruction (or a peer's, within a confirmed delete). */
    fun removeFile(
        path: String,
        roundId: String,
        expectedSha256: String? = null,
        verifyExpected: Boolean = false,
    ): Boolean {
        val removed = applier.delete(path, roundId, expectedSha256, verifyExpected)
        val previous = state.local[path]
        if (!removed) return false
        state = state.copy(
            local = state.local - path,
            tombstones = if (previous != null && !state.tombstones.containsKey(path)) {
                state.tombstones + (path to Tombstone(
                    deletedAt = System.currentTimeMillis(),
                    lastSha256 = previous.sha256,
                ))
            } else {
                state.tombstones
            },
        )
        return true
    }

    /**
     * Advances the group baseline for [paths] to whatever this device now holds.
     *
     * Only called for paths that the whole round agreed on. A path that needed
     * a user decision and was skipped is not passed here, which is what keeps
     * the "there is no defensible default" state from silently resolving.
     */
    fun commitRound(agreedAt: Long, paths: Collection<String>) {
        paths.forEach(applier::assertSyncablePath)
        val baseline = LinkedHashMap(state.baseline)
        for (path in paths) {
            val record = state.local[path]
            val tombstone = state.tombstones[path]
            when {
                record != null -> baseline[path] = BaselineEntry(
                    sha256 = record.sha256,
                    size = record.size,
                    mtime = record.mtime,
                    agreedAt = agreedAt,
                    deleted = false,
                )
                tombstone != null -> baseline[path] = BaselineEntry(
                    sha256 = tombstone.lastSha256,
                    size = 0,
                    mtime = tombstone.deletedAt,
                    agreedAt = agreedAt,
                    deleted = true,
                )
                else -> baseline.remove(path)
            }
        }
        state = state.copy(baseline = baseline)
    }

    /** Persists a baseline update atomically from the endpoint's in-memory view. */
    fun commitRoundAndSave(agreedAt: Long, paths: Collection<String>) {
        val previous = state
        try {
            commitRound(agreedAt, paths)
            state = state.copy(pendingCommit = null)
            save()
        } catch (e: Throwable) {
            state = previous
            throw e
        }
    }

    /**
     * Commits the participant baseline with a durable rollback record until
     * the coordinator confirms that it saved the same agreement.
     */
    fun commitRoundWithJournal(roundId: String, agreedAt: Long, paths: Collection<String>) {
        val previous = state
        try {
            val before = paths.distinct().associateWith { state.baseline[it] }
            commitRound(agreedAt, before.keys)
            val journal = PendingRoundCommit(
                roundId = roundId,
                paths = before.mapValues { (path, oldBaseline) ->
                    PendingBaselineChange(
                        previous = oldBaseline,
                        committed = state.baseline[path],
                    )
                },
            )
            state = state.copy(pendingCommit = journal)
            save()
        } catch (e: Throwable) {
            state = previous
            throw e
        }
    }

    /** Clears the rollback record once the coordinator confirms its commit. */
    fun acknowledgeRoundCommit(roundId: String) {
        val pending = state.pendingCommit ?: return
        if (pending.roundId != roundId) {
            throw IOException("确认的同步轮次与待提交记录不匹配")
        }
        val previous = state
        try {
            state = state.copy(pendingCommit = null)
            save()
        } catch (e: Throwable) {
            state = previous
            throw e
        }
    }

    /**
     * Resolves a commit whose final acknowledgement may have been lost.
     * If the coordinator manifest carries the proposed baseline, keep it;
     * otherwise restore this endpoint's previous baseline before planning.
     */
    fun reconcilePendingCommit(coordinator: DeviceManifest): Boolean {
        val pending = state.pendingCommit ?: return false
        val coordinatorCommitted = pending.paths.all { (path, change) ->
            baselineMatches(coordinator.baseline[path], change.committed)
        }
        val previous = state
        try {
            if (!coordinatorCommitted) {
                val baseline = LinkedHashMap(state.baseline)
                pending.paths.forEach { (path, change) ->
                    if (change.previous == null) baseline.remove(path)
                    else baseline[path] = change.previous
                }
                state = state.copy(baseline = baseline, pendingCommit = null)
            } else {
                state = state.copy(pendingCommit = null)
            }
            save()
            return !coordinatorCommitted
        } catch (e: Throwable) {
            state = previous
            throw e
        }
    }

    /**
     * Refreshes the local record for a path from disk without a full scan.
     * Used after a backup or a rename where the caller already knows the file.
     */
    fun refreshRecord(path: String): FileRecord? {
        applier.assertSyncablePath(path)
        val file = File(root, path)
        if (!file.isFile) return null
        return FileRecord(
            sha256 = Hashing.sha256(file),
            size = file.length(),
            mtime = file.lastModified(),
        )
    }

    fun requireWritableRoot() {
        if (!root.isDirectory && !root.mkdirs()) {
            throw IOException("同步根目录不存在且无法创建: $root")
        }
    }

    /**
     * Serializes one complete network round with every other local endpoint
     * round. A failed acquisition rejects the competing round before it can
     * observe or mutate a partially updated manifest.
     */
    fun <T> withRoundLock(block: () -> T): T {
        val permit = tryAcquireRoundPermit()
            ?: throw IOException("本机已有另一轮同步正在进行")
        return try {
            block()
        } finally {
            permit.close()
        }
    }

    private fun syncableState(source: SyncState): SyncState = source.copy(
        local = source.local.filterKeys(::isSyncablePath),
        tombstones = source.tombstones.filterKeys(::isSyncablePath),
        baseline = source.baseline.filterKeys(::isSyncablePath),
        pendingCommit = source.pendingCommit?.let { pending ->
            val paths = pending.paths.filterKeys(::isSyncablePath)
            if (paths.isEmpty()) null else pending.copy(paths = paths)
        },
    )

    private fun baselineMatches(actual: BaselineEntry?, expected: BaselineEntry?): Boolean =
        when {
            actual == null || expected == null -> actual == expected
            else -> actual.sha256 == expected.sha256 &&
                    actual.size == expected.size &&
                    actual.deleted == expected.deleted &&
                    actual.agreedAt == expected.agreedAt &&
                    (expected.deleted || actual.mtime == expected.mtime)
        }

    private fun isSyncablePath(path: String): Boolean {
        val normalized = runCatching { PathGuard.normalize(path) }.getOrNull() ?: return false
        return normalized == path && !excludeRules.excludesPath(normalized)
    }

    /** Exclusive permit for a suspending operation that must not overlap a round. */
    fun tryAcquireRoundPermit(): AutoCloseable? {
        if (!roundPermit.tryAcquire()) return null
        val released = AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) roundPermit.release()
        }
    }

    companion object {
        /** `root` is the Rime user directory; `metaDir` is the sibling `rime-lan-sync/`. */
        fun open(root: File, metaDir: File): Endpoint =
            Endpoint(root, metaDir, StateStore(File(metaDir, "state.json")))

        /** Where the metadata lives for a given Rime user directory. */
        fun metaDirFor(root: File): File = File(root.parentFile, "rime-lan-sync")
    }
}
