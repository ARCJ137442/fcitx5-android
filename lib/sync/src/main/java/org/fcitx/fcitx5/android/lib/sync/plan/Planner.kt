/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.plan

import org.fcitx.fcitx5.android.lib.sync.model.BaselineEntry
import org.fcitx.fcitx5.android.lib.sync.model.DeviceManifest
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone
import org.fcitx.fcitx5.android.lib.sync.scan.ExcludeRules

/**
 * Pure, side-effect-free merge of several device manifests.
 *
 * The key invariant is that a device's own baseline is the fork point. A
 * device that was offline keeps an old baseline; if it edited the file since,
 * `file != baseline` while other devices already advanced past that baseline,
 * so the edit is a fork and must not win by mtime. A device whose file already
 * equals the group baseline is never considered modified, even if its local
 * baseline record is missing (e.g. a newly joined device).
 */
object Planner {

    /** A manifest flattened for one path. */
    data class DeviceView(
        val deviceId: String,
        val deviceName: String,
        val record: FileRecord?,
        val tombstone: Tombstone?,
        val baseline: BaselineEntry?,
    )

    fun plan(manifests: List<DeviceManifest>, ignoredPaths: Set<String> = emptySet()): SyncPlan {
        require(manifests.map { it.deviceId }.distinct().size == manifests.size) {
            "duplicate device id in manifests"
        }
        if (manifests.isEmpty()) return SyncPlan(emptyList())
        val paths = sortedSetOf<String>()
        for (manifest in manifests) {
            paths += manifest.files.keys
            paths += manifest.tombstones.keys
            paths += manifest.baseline.keys
        }
        val resolutions = paths.mapNotNull { path ->
            if (path in ignoredPaths) return@mapNotNull null
            // Defence in depth: the scanner already drops these locally, but a
            // peer's manifest is untrusted input and must not be able to make
            // the plan touch `user.yaml`, `build/`, `*.userdb/` and friends.
            if (ExcludeRules.Default.excludesPath(path)) return@mapNotNull null
            resolve(
                path,
                manifests.map { manifest ->
                    DeviceView(
                        deviceId = manifest.deviceId,
                        deviceName = manifest.deviceName,
                        record = manifest.files[path],
                        tombstone = manifest.tombstones[path],
                        baseline = manifest.baseline[path],
                    )
                }
            )
        }
        return SyncPlan(resolutions)
    }

    fun resolve(path: String, input: List<DeviceView>): FileResolution? {
        if (input.isEmpty()) return null
        require(input.map { it.deviceId }.distinct().size == input.size) {
            "duplicate device id for $path"
        }
        // A live file and a tombstone on the same device cannot both be true;
        // the live file wins and the tombstone is treated as stale.
        //
        // Ordered by device id: the resolution carries the device list, and
        // the same manifests in a different order must produce an identical
        // plan, not just identical verdicts.
        val views = input.map {
            if (it.record != null && it.tombstone != null) it.copy(tombstone = null) else it
        }.sortedBy { it.deviceId }
        val present = views.filter { it.record != null }
        val tombstoned = views.filter { it.record == null && it.tombstone != null }
        val absent = views.filter { it.record == null && it.tombstone == null }
        val groupBaseline = newestBaseline(views)
        val baselineAmbiguous = newestBaselineTierConflicts(views)

        if (present.isEmpty()) {
            if (tombstoned.isNotEmpty()) {
                return deletedResolution(path, views, tombstoned)
            }
            val baseline = groupBaseline ?: return null
            // With no live copy anywhere, the newest baseline alone decides
            // between "deleted" and "lost". Two contradicting records at the
            // same age mean that question is unanswerable, and answering it
            // by whichever record came first would flip the result on
            // manifest order.
            if (baselineAmbiguous) {
                return ambiguousBaselineResolution(path, views)
            }
            if (baseline.deleted) {
                return deletedResolution(path, views, emptyList())
            }
            // The baseline says the content existed, but no reachable device
            // has it any more and no one deleted it. Do not silently forget it.
            return FileResolution(
                path = path,
                state = FileState.MISSING,
                winner = null,
                delete = null,
                devices = views.map { it.toState(DeviceFileStatus.ABSENT) },
                needsUserChoice = true,
                reason = "所有可达设备都缺少该文件，且没有删除记录",
            )
        }

        if (tombstoned.isNotEmpty()) {
            return deleteResolution(path, views, present, tombstoned)
        }
        return liveResolution(path, views, present, absent, groupBaseline, baselineAmbiguous)
    }

    private fun deletedResolution(
        path: String,
        views: List<DeviceView>,
        tombstoned: List<DeviceView>,
    ): FileResolution {
        // A device that simply lacks the file while holding a live baseline
        // has lost content somewhere; one tombstone must not speak for the
        // whole group. Only when every device either has a tombstone or a
        // deleted baseline is the delete actually group-wide.
        val uncertain = views.filter { view ->
            view.record == null && view.tombstone == null &&
                    view.baseline != null && !view.baseline.deleted
        }
        val confirmed = uncertain.isEmpty()
        val newest = newestTombstone(tombstoned)?.tombstone?.lastSha256
            ?: views.mapNotNull { it.baseline }.filter { it.deleted }
                .maxWithOrNull(compareBy<BaselineEntry> { it.agreedAt }.thenBy { it.sha256 })
                ?.sha256
            ?: ""
        return FileResolution(
            path = path,
            state = if (confirmed) FileState.DELETED else FileState.DELETE_PENDING,
            winner = null,
            delete = DeleteDecision(
                deletedBy = tombstoned.map { it.deviceId },
                lastSha256 = newest,
                survivors = emptyList(),
            ),
            devices = views.map { view ->
                if (view.tombstone != null) {
                    view.toState(DeviceFileStatus.DELETED)
                } else {
                    view.toState(DeviceFileStatus.ABSENT)
                }
            },
            needsUserChoice = !confirmed,
            reason = if (confirmed) {
                "所有可达设备都已删除"
            } else {
                "有设备缺少该文件但没有删除记录，删除未全组确认"
            },
        )
    }

    private fun deleteResolution(
        path: String,
        views: List<DeviceView>,
        present: List<DeviceView>,
        tombstoned: List<DeviceView>,
    ): FileResolution {
        val deletedShas = tombstoned.mapNotNull { it.tombstone?.lastSha256 }.toSet()
        val newest = newestTombstone(tombstoned)!!.tombstone!!
        val newerContent = present.any { it.record!!.sha256 !in deletedShas }
        val state = if (newerContent) FileState.DELETE_CONFLICT else FileState.DELETE_PENDING
        // `views` is already ordered by device id, so the derived lists are too.
        val survivors = present.map { it.deviceId }
        val devices = views.map { view ->
            when {
                view.record != null -> {
                    val newer = view.record.sha256 !in deletedShas
                    view.toState(
                        status = when {
                            state == FileState.DELETE_PENDING -> DeviceFileStatus.TO_BE_DELETED
                            newer -> DeviceFileStatus.MODIFIED
                            else -> DeviceFileStatus.BEHIND
                        },
                        // Deletion is never automatic; the UI asks first.
                        needsDelete = state == FileState.DELETE_PENDING,
                    )
                }

                view.tombstone != null -> view.toState(DeviceFileStatus.DELETED)
                else -> view.toState(DeviceFileStatus.ABSENT)
            }
        }
        return FileResolution(
            path = path,
            state = state,
            winner = null,
            delete = DeleteDecision(
                deletedBy = tombstoned.map { it.deviceId },
                lastSha256 = newest.lastSha256,
                survivors = survivors,
            ),
            devices = devices,
            needsUserChoice = true,
            reason = if (state == FileState.DELETE_CONFLICT) {
                "删除与其他设备上的新版本冲突"
            } else {
                "删除等待用户确认"
            },
        )
    }

    private fun liveResolution(
        path: String,
        views: List<DeviceView>,
        present: List<DeviceView>,
        absent: List<DeviceView>,
        groupBaseline: BaselineEntry?,
        baselineAmbiguous: Boolean,
    ): FileResolution {
        val candidates = candidatesOf(present)
        val modified = present.filter { isModified(it, groupBaseline) }

        // The newest agreed content exists only in the baseline and on no
        // device (for example a device that held it lost the file). Rolling
        // every device back to an older copy would destroy it silently, so
        // planning may continue only when the surviving candidate is a
        // *provable* supersession of that agreed version: some device holds
        // exactly the agreed baseline in its own baseline record and moved on
        // from it. Nothing else may stand in for content nobody has any more.
        //
        // `agreedSha` is the newest agreed hash, present only when no device
        // still holds it.
        // Two devices claiming different content as the same agreement
        // generation makes every "is this the agreed version?" question
        // unanswerable, so nothing may be concluded without the user.
        if (baselineAmbiguous) {
            return conflictResolution(
                path, views, candidates, groupBaseline,
                "多个设备报告了同一时间、不同内容的基线",
                forceUserChoice = true,
            )
        }
        val agreedSha = groupBaseline
            ?.takeUnless { it.deleted }
            ?.sha256
            ?.takeIf { sha -> candidates.none { it.sha256 == sha } }
        val agreedMissing = agreedSha != null && absent.isNotEmpty()
        // A holder whose own baseline *is* the agreed version provably edited
        // it; because that hash is in no candidate, such a device necessarily
        // holds different content.
        val provableForward = agreedSha != null &&
                present.any { it.baseline?.sha256 == agreedSha }
        val staleFork = if (agreedSha != null) {
            // Every other modified holder is an unprovable fork: its baseline
            // is not the newest agreed version, so its edit may branch off a
            // lineage the group already moved past. A device holding exactly
            // its own recorded baseline is merely behind and is not counted
            // here.
            present.filter { view ->
                isModified(view, groupBaseline) && view.baseline?.sha256 != agreedSha
            }
        } else {
            emptyList()
        }
        if (agreedMissing && !(provableForward && staleFork.isEmpty())) {
            return FileResolution(
                path = path,
                state = FileState.MISSING,
                winner = null,
                delete = null,
                devices = views.map { view ->
                    view.toState(
                        status = when {
                            view.record == null -> DeviceFileStatus.ABSENT
                            view.record.sha256 == agreedSha ->
                                DeviceFileStatus.IN_SYNC

                            else -> DeviceFileStatus.MODIFIED
                        },
                        needsContent = false,
                    )
                },
                candidates = candidates,
                needsUserChoice = true,
                reason = "最新已确认的版本在所有可达设备上都不存在",
            )
        }

        if (candidates.size == 1) {
            val winner = candidates.single()
            val state = if (absent.isEmpty()) FileState.SYNCED else FileState.MISSING
            return settledResolution(
                path = path,
                views = views,
                winner = winner,
                state = state,
                candidates = candidates,
                needsUserChoice = false,
                reason = if (state == FileState.SYNCED) "" else "有设备尚未拥有该文件",
                groupBaseline = groupBaseline,
            )
        }

        if (modified.isEmpty()) {
            // No device changed its file, yet contents differ. The baselines
            // themselves diverged; the newest agreed baseline is authoritative.
            val newest = newestBaselineGroup(views)
            val newestShas = newest.mapNotNull {
                it.baseline?.takeIf { baseline -> !baseline.deleted }?.sha256
            }.distinct()
            val winnerSha = newestShas.singleOrNull()
            val winner = winnerSha?.let { sha -> candidates.firstOrNull { it.sha256 == sha } }
            if (winner != null) {
                return settledResolution(
                    path = path,
                    views = views,
                    winner = winner,
                    state = FileState.PENDING,
                    candidates = candidates,
                    needsUserChoice = false,
                    reason = "落后的设备将快进到最新基线",
                    groupBaseline = groupBaseline,
                )
            }
            return conflictResolution(
                path, views, candidates, groupBaseline,
                "各端内容不同，且没有可证明的最新基线"
            )
        }

        if (modified.size == 1) {
            val mover = modified.single()
            val others = present.filter { it.deviceId != mover.deviceId }
            val base = mover.baseline
            // Fast-forward is only safe when the edit is based on the newest
            // baseline anyone confirmed. A device that is currently absent but
            // holds a newer baseline proves a newer agreed version exists,
            // so the mover's edit is a fork even if every present device
            // still has the old content.
            val newerBaselineElsewhere = views.any { view ->
                val baseline = view.baseline ?: return@any false
                if (baseline.deleted) return@any false
                if (baseline.agreedAt <= (base?.agreedAt ?: Long.MIN_VALUE)) return@any false
                base == null || baseline.sha256 != base.sha256
            }
            val safe = when {
                newerBaselineElsewhere -> false
                base == null -> others.isEmpty()
                base.deleted -> others.isEmpty()
                // A device that simply has not caught up yet must not veto a
                // provable forward edit: it holds an older agreed version and
                // will fast-forward together with everyone else. Only content
                // that diverges from [base] blocks the fast-forward.
                else -> others.all { isBehindOrEqual(it, base) }
            }
            if (safe) {
                val winner = candidates.first { it.sha256 == mover.record!!.sha256 }
                return settledResolution(
                    path = path,
                    views = views,
                    winner = winner,
                    state = FileState.PENDING,
                    candidates = candidates,
                    needsUserChoice = false,
                    reason = "单端修改，可快进",
                    groupBaseline = groupBaseline,
                )
            }
            return conflictResolution(
                path, views, candidates, groupBaseline,
                "修改基于旧基线，与其他设备分叉"
            )
        }

        val modifiedShas = modified.map { it.record!!.sha256 }.distinct()
        if (modifiedShas.size == 1) {
            val winner = candidates.first { it.sha256 == modifiedShas.single() }
            val unmodified = present.filter { view ->
                modified.none { it.deviceId == view.deviceId }
            }
            val safe = unmodified.isEmpty() ||
                    (unmodified.maxOf { it.baseline?.agreedAt ?: 0L } <=
                            modified.maxOf { it.baseline?.agreedAt ?: 0L })
            if (safe) {
                return settledResolution(
                    path = path,
                    views = views,
                    winner = winner,
                    state = FileState.PENDING,
                    candidates = candidates,
                    needsUserChoice = false,
                    reason = "多端修改结果一致",
                    groupBaseline = groupBaseline,
                )
            }
            return conflictResolution(
                path, views, candidates, groupBaseline,
                "未修改设备持有更新的基线，修改端可能是离线分叉"
            )
        }
        return conflictResolution(
            path, views, candidates, groupBaseline,
            "多端修改内容不同"
        )
    }

    private fun settledResolution(
        path: String,
        views: List<DeviceView>,
        winner: VersionCandidate,
        state: FileState,
        candidates: List<VersionCandidate>,
        needsUserChoice: Boolean,
        reason: String,
        groupBaseline: BaselineEntry?,
    ): FileResolution {
        val devices = views.map { view ->
            val record = view.record
            when {
                record != null -> {
                    val inWinner = record.sha256 == winner.sha256
                    view.toState(
                        status = when {
                            inWinner -> DeviceFileStatus.IN_SYNC
                            isModified(view, groupBaseline) -> DeviceFileStatus.MODIFIED
                            else -> DeviceFileStatus.BEHIND
                        },
                        needsContent = !inWinner,
                    )
                }

                view.tombstone != null -> view.toState(
                    DeviceFileStatus.DELETED,
                    needsContent = true,
                )

                else -> view.toState(DeviceFileStatus.ABSENT, needsContent = true)
            }
        }
        return FileResolution(
            path = path,
            state = state,
            winner = winner,
            delete = null,
            devices = devices,
            candidates = candidates,
            needsUserChoice = needsUserChoice,
            reason = reason,
        )
    }

    private fun conflictResolution(
        path: String,
        views: List<DeviceView>,
        candidates: List<VersionCandidate>,
        groupBaseline: BaselineEntry?,
        reason: String,
        forceUserChoice: Boolean = false,
    ): FileResolution {
        // The mtime default is only meaningful when the records agree on what
        // the group already reached. If they contradict each other, no
        // automatic pick is defensible.
        val default = if (forceUserChoice) null else ConflictResolver.defaultWinner(candidates)
        val devices = views.map { view ->
            val record = view.record
            when {
                record != null -> {
                    val isDefault = default != null && record.sha256 == default.sha256
                    view.toState(
                        status = when {
                            isDefault -> DeviceFileStatus.IN_SYNC
                            // Judging every device against one arbitrarily
                            // chosen "newest" baseline would flip its label
                            // with manifest order, so each device is judged
                            // against the version it last agreed on itself.
                            forceUserChoice -> if (matchesOwnBaseline(view)) {
                                DeviceFileStatus.IN_SYNC
                            } else {
                                DeviceFileStatus.MODIFIED
                            }

                            isModified(view, groupBaseline) -> DeviceFileStatus.MODIFIED
                            else -> DeviceFileStatus.BEHIND
                        },
                        // No default means no device is preselected to receive
                        // content; the user picks the source first.
                        needsContent = default != null && !isDefault,
                    )
                }

                view.tombstone != null -> view.toState(DeviceFileStatus.DELETED)
                else -> view.toState(DeviceFileStatus.ABSENT, needsContent = default != null)
            }
        }
        return FileResolution(
            path = path,
            state = FileState.CONFLICT,
            winner = default,
            delete = null,
            devices = devices,
            candidates = candidates,
            needsUserChoice = forceUserChoice ||
                    ConflictResolver.needsUserChoice(candidates),
            reason = reason,
        )
    }

    private fun candidatesOf(present: List<DeviceView>): List<VersionCandidate> {
        val bySha = LinkedHashMap<String, MutableList<DeviceView>>()
        for (view in present) {
            bySha.getOrPut(view.record!!.sha256) { mutableListOf() } += view
        }
        val versions = bySha.map { (sha, devices) ->
            // Sort the (id, name) pairs together: sorting the two lists
            // separately would pair a device id with another device's name.
            val ordered = devices.sortedBy { it.deviceId }
            VersionCandidate(
                sha256 = sha,
                size = devices.first().record!!.size,
                mtime = devices.maxOf { it.record!!.mtime },
                deviceIds = ordered.map { it.deviceId },
                deviceNames = ordered.map { it.deviceName },
            )
        }
        return ConflictResolver.candidates(versions)
    }

    /**
     * Newest tombstone, tie-broken by hash so two tombstones written in the
     * same second resolve the same way regardless of manifest order.
     */
    private fun newestTombstone(tombstoned: List<DeviceView>): DeviceView? =
        tombstoned.maxWithOrNull(
            compareBy<DeviceView> { it.tombstone!!.deletedAt }
                .thenBy { it.tombstone!!.lastSha256 }
                .thenBy { it.deviceId }
        )

    private fun newestBaseline(views: List<DeviceView>): BaselineEntry? =
        views.mapNotNull { it.baseline }
            .maxWithOrNull(compareBy<BaselineEntry> { it.agreedAt }.thenBy { it.sha256 })

    /**
     * Two devices can report the same `agreedAt` with different hashes. That
     * means two different versions claim to be the current agreement, and
     * nothing in the data says which one the group really reached. Picking
     * by manifest order would make the outcome depend on who happened to
     * appear first, so the planner treats it as a conflict instead.
     */
    private fun newestBaselineTierConflicts(views: List<DeviceView>): Boolean {
        val entries = views.mapNotNull { it.baseline }
        if (entries.isEmpty()) return false
        val newestAt = entries.maxOf { it.agreedAt }
        return entries.filter { it.agreedAt == newestAt }
            .map { it.sha256 to it.deleted }
            .distinct()
            .size > 1
    }

    /**
     * Resolution for a path whose devices report contradicting baselines at
     * the same agreement age. Nothing about it can be concluded, so every
     * device is reported as absent, no winner or delete decision is offered,
     * and the user has to look at it.
     */
    private fun ambiguousBaselineResolution(
        path: String,
        views: List<DeviceView>,
    ): FileResolution = FileResolution(
        path = path,
        state = FileState.MISSING,
        winner = null,
        delete = null,
        devices = views.map { it.toState(DeviceFileStatus.ABSENT) },
        candidates = emptyList(),
        needsUserChoice = true,
        reason = "多个设备报告了同一时间、不同内容的基线",
    )

    /**
     * Devices carrying a baseline of the newest agreement age. Callers only
     * reach this when that tier agrees on one hash — a tier with conflicting
     * hashes is handled as a conflict before this point.
     */
    private fun newestBaselineGroup(views: List<DeviceView>): List<DeviceView> {
        val newestAt = views.mapNotNull { it.baseline }.maxOfOrNull { it.agreedAt }
            ?: return emptyList()
        return views.filter { it.baseline?.agreedAt == newestAt }
    }

    /**
     * True when a non-modified device holds either exactly the version the
     * mover edited, or the version that device last agreed on under a strictly
     * older agreement. Both cases mean it is behind rather than divergent, so
     * it will fast-forward to the edit instead of having to be reconciled.
     *
     * Anything else — a different agreed version at the same age, content that
     * no longer matches the device's own baseline, or no baseline at all — is
     * treated as divergence and keeps the plan a conflict.
     */
    private fun isBehindOrEqual(view: DeviceView, base: BaselineEntry): Boolean {
        val record = view.record ?: return false
        if (record.sha256 == base.sha256) return true
        val baseline = view.baseline ?: return false
        if (baseline.deleted) return false
        if (baseline.sha256 != record.sha256) return false
        return baseline.agreedAt < base.agreedAt
    }

    /**
     * A device is modified when its content differs from the version it last
     * agreed on. Content that already equals the group baseline is adopted
     * rather than flagged, which avoids fake conflicts when a device joins an
     * existing group or lost its local baseline record.
     */
    /** True when the device's content is exactly the version it last agreed on. */
    private fun matchesOwnBaseline(view: DeviceView): Boolean {
        val record = view.record ?: return false
        val baseline = view.baseline ?: return false
        return !baseline.deleted && baseline.sha256 == record.sha256
    }

    private fun isModified(view: DeviceView, groupBaseline: BaselineEntry?): Boolean {
        val record = view.record ?: return false
        val baseline = view.baseline
        if (baseline != null && !baseline.deleted && baseline.sha256 == record.sha256) {
            return false
        }
        if (groupBaseline != null && !groupBaseline.deleted &&
            groupBaseline.sha256 == record.sha256
        ) {
            return false
        }
        return true
    }

    private fun DeviceView.toState(
        status: DeviceFileStatus,
        needsContent: Boolean = false,
        needsDelete: Boolean = false,
    ) = DeviceFileState(
        deviceId = deviceId,
        deviceName = deviceName,
        status = status,
        record = record,
        tombstone = tombstone,
        baseline = baseline,
        needsContent = needsContent,
        needsDelete = needsDelete,
    )
}
