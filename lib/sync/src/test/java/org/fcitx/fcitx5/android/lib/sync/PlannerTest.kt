/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.model.BaselineEntry
import org.fcitx.fcitx5.android.lib.sync.model.DeviceManifest
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone
import org.fcitx.fcitx5.android.lib.sync.plan.ConflictResolver
import org.fcitx.fcitx5.android.lib.sync.plan.DeviceFileStatus
import org.fcitx.fcitx5.android.lib.sync.plan.FileState
import org.fcitx.fcitx5.android.lib.sync.plan.Planner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {

    private val path = "custom_phrase.txt"

    @Test
    fun syncedWhenAllDevicesMatchBaseline() {
        val plan = plan(
            manifest("A", files = mapOf(path to rec("X")), baseline = mapOf(path to base("X"))),
            manifest("B", files = mapOf(path to rec("X")), baseline = mapOf(path to base("X"))),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.SYNCED, file.state)
        assertEquals("X", file.winner?.sha256)
        assertFalse(file.needsUserChoice)
        assertTrue(file.devices.all { it.status == DeviceFileStatus.IN_SYNC })
        assertTrue(file.devices.none { it.needsContent || it.needsDelete })
    }

    @Test
    fun singleModificationFastForwards() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("OLD")),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("OLD")),
                baseline = mapOf(path to base("OLD")),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.PENDING, file.state)
        assertEquals("NEW", file.winner?.sha256)
        val b = file.devices.first { it.deviceId == "B" }
        assertTrue(b.needsContent)
        assertEquals(DeviceFileStatus.BEHIND, b.status)
    }

    @Test
    fun twoDivergentEditsConflictWithNewestDefault() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("OLD")),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("OTHER", mtime = 1_000)),
                baseline = mapOf(path to base("OLD")),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.CONFLICT, file.state)
        assertEquals("NEW", file.winner?.sha256)
        assertFalse(file.needsUserChoice)
        assertEquals(2, file.candidates.size)
    }

    @Test
    fun tieWithinTwoSecondsForcesManualChoice() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 1_500)),
                baseline = mapOf(path to base("OLD")),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("OTHER", mtime = 1_000)),
                baseline = mapOf(path to base("OLD")),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.CONFLICT, file.state)
        assertNull(file.winner)
        assertTrue(file.needsUserChoice)
    }

    @Test
    fun offlineForkFromOldBaselineConflicts() {
        // A edited OLD offline while B advanced the group baseline to BASE.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("OLD", agreedAt = 1_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("BASE")),
                baseline = mapOf(path to base("BASE", agreedAt = 2_000)),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.CONFLICT, file.state)
        assertEquals("修改基于旧基线，与其他设备分叉", file.reason)
    }

    @Test
    fun newFileOnOneDeviceIsMissingOnTheOther() {
        val plan = plan(
            manifest("A", files = mapOf(path to rec("NEW"))),
            manifest("B"),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.MISSING, file.state)
        assertEquals("NEW", file.winner?.sha256)
        val b = file.devices.first { it.deviceId == "B" }
        assertEquals(DeviceFileStatus.ABSENT, b.status)
        assertTrue(b.needsContent)
    }

    @Test
    fun identicalIndependentEditsConverge() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("SAME")),
                baseline = mapOf(path to base("OLD")),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("SAME")),
                baseline = mapOf(path to base("OLD")),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.SYNCED, file.state)
        assertEquals("SAME", file.winner?.sha256)
    }

    @Test
    fun deletePendingWhenSurvivorHoldsDeletedVersion() {
        val plan = plan(
            manifest("A", tombstones = mapOf(path to tomb("OLD"))),
            manifest(
                "B",
                files = mapOf(path to rec("OLD")),
                baseline = mapOf(path to base("OLD")),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.DELETE_PENDING, file.state)
        assertNull(file.winner)
        assertNotNull(file.delete)
        assertEquals("OLD", file.delete!!.lastSha256)
        assertTrue(file.needsUserChoice)
        val b = file.devices.first { it.deviceId == "B" }
        assertEquals(DeviceFileStatus.TO_BE_DELETED, b.status)
        assertTrue(b.needsDelete)
    }

    @Test
    fun deleteConflictWhenSurvivorModified() {
        val plan = plan(
            manifest("A", tombstones = mapOf(path to tomb("OLD"))),
            manifest(
                "B",
                files = mapOf(path to rec("NEWER")),
                baseline = mapOf(path to base("OLD")),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.DELETE_CONFLICT, file.state)
        assertTrue(file.needsUserChoice)
        assertTrue(file.devices.first { it.deviceId == "B" }.needsDelete.not())
    }

    @Test
    fun deleteConflictWhenSurvivorHasNewerAgreedVersion() {
        val plan = plan(
            manifest("A", tombstones = mapOf(path to tomb("OLD"))),
            manifest(
                "B",
                files = mapOf(path to rec("NEWER")),
                baseline = mapOf(path to base("NEWER")),
            ),
        )
        assertEquals(FileState.DELETE_CONFLICT, plan.byPath(path)!!.state)
    }

    @Test
    fun allTombstonesMeanDeleted() {
        val plan = plan(
            manifest("A", tombstones = mapOf(path to tomb("OLD"))),
            manifest("B", tombstones = mapOf(path to tomb("OLD"))),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.DELETED, file.state)
        assertFalse(file.needsUserChoice)
        assertTrue(file.devices.all { it.status == DeviceFileStatus.DELETED })
    }

    @Test
    fun absentDeviceDoesNotBlockDeletion() {
        val plan = plan(
            manifest("A", tombstones = mapOf(path to tomb("OLD"))),
            manifest("B"),
            manifest("C"),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.DELETED, file.state)
        assertFalse(file.needsUserChoice)
        assertTrue(file.devices.filter { it.deviceId != "A" }
            .all { it.status == DeviceFileStatus.ABSENT })
    }

    @Test
    fun oneTombstoneWithLostCopyElsewhereIsNotGroupWideDelete() {
        // A deleted; B lost the file but its baseline still says it existed.
        val plan = plan(
            manifest("A", tombstones = mapOf(path to tomb("OLD"))),
            manifest("B", baseline = mapOf(path to base("OLD"))),
        )
        val file = plan.byPath(path)!!
        assertTrue("one tombstone must not speak for the group", file.needsUserChoice)
        assertEquals(FileState.DELETE_PENDING, file.state)
    }

    @Test
    fun deletedBaselineOnEveryDeviceCountsAsDeleted() {
        val plan = plan(
            manifest(
                "A",
                baseline = mapOf(path to base("OLD", deleted = true)),
            ),
            manifest(
                "B",
                baseline = mapOf(path to base("OLD", deleted = true)),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.DELETED, file.state)
        assertFalse(file.needsUserChoice)
    }

    @Test
    fun newerBaselineOnAnotherDeviceBlocksFastForward() {
        // A edited X; B still holds X; C holds Y and recorded Y as the newest
        // baseline. A's edit is based on a stale baseline, so it must not
        // fast-forward over the newer agreed version.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("X", agreedAt = 1_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("X")),
                baseline = mapOf(path to base("X", agreedAt = 1_000)),
            ),
            manifest(
                "C",
                files = mapOf(path to rec("Y")),
                baseline = mapOf(path to base("Y", agreedAt = 2_000)),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.CONFLICT, file.state)
        assertEquals("修改基于旧基线，与其他设备分叉", file.reason)
    }

    @Test
    fun forwardEditFromCurrentBaselineStillFastForwardsToAbsentDevice() {
        // A edited OLD into NEW; its baseline is OLD, which is still the
        // newest group baseline. B simply lacks the file. This is an ordinary
        // one-source fill and must keep its default, not become a manual choice.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("OLD", agreedAt = 1_000)),
            ),
            manifest("B"),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.MISSING, file.state)
        assertEquals("NEW", file.winner?.sha256)
        assertFalse(file.needsUserChoice)
        assertTrue(file.devices.first { it.deviceId == "B" }.needsContent)
    }

    @Test
    fun unmodifiedBehindDeviceDoesNotVetoProvableForwardEdit() {
        // Triad: A provably edits the agreed baseline OLD into NEW. B merely
        // holds its own older baseline LEGACY and did not modify anything.
        // C lacks the file. B being behind must not turn the fill into a
        // manual choice.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("OLD", agreedAt = 2_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("LEGACY")),
                baseline = mapOf(path to base("LEGACY", agreedAt = 1_000)),
            ),
            manifest("C", baseline = mapOf(path to base("OLD", agreedAt = 2_000))),
        )
        val file = plan.byPath(path)!!
        assertEquals("NEW", file.winner?.sha256)
        assertFalse(file.needsUserChoice)
        assertTrue(file.devices.first { it.deviceId == "C" }.needsContent)
    }

    @Test
    fun absentHolderOfNewestBaselineStopsSingleCandidateDefault() {
        // A still holds X unchanged; C is absent but recorded the newer Y as
        // the agreed version, and no device has Y any more. X must not become
        // a no-question default, which would quietly roll the baseline back
        // from Y to X.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("X")),
                baseline = mapOf(path to base("X", agreedAt = 1_000)),
            ),
            manifest("C", baseline = mapOf(path to base("Y", agreedAt = 2_000))),
        )
        val file = plan.byPath(path)!!
        assertTrue("losing Y must be reported, not silently replaced by X", file.needsUserChoice)
        assertEquals(FileState.MISSING, file.state)
    }

    @Test
    fun unmodifiedLegacyHolderDoesNotTurnForwardEditIntoConflict() {
        // A provably edits the agreed baseline OLD into NEW. B never modified
        // anything; it is simply still on its own older baseline LEGACY.
        // C lacks the file. B is behind, not divergent, so this stays an
        // ordinary fast-forward.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("OLD", agreedAt = 2_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("LEGACY", mtime = 8_000)),
                baseline = mapOf(path to base("LEGACY", agreedAt = 1_000)),
            ),
            manifest("C", baseline = mapOf(path to base("OLD", agreedAt = 2_000))),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.PENDING, file.state)
        assertEquals("NEW", file.winner?.sha256)
        assertFalse(file.needsUserChoice)
        val b = file.devices.first { it.deviceId == "B" }
        assertTrue("the behind device must be told to take NEW", b.needsContent)
    }

    @Test
    fun modifiedDeviceAtSameBaselineAgeStillConflicts() {
        // Unlike the case above, B changed its file away from its own baseline
        // while sitting on the same agreement generation as A: two real edits
        // must not be collapsed into a fast-forward.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("OLD", agreedAt = 2_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("OTHER", mtime = 1_000)),
                baseline = mapOf(path to base("OLD", agreedAt = 2_000)),
            ),
        )
        assertEquals(FileState.CONFLICT, plan.byPath(path)!!.state)
    }

    @Test
    fun contentDivergingFromMoversBaselineStillBlocksFastForward() {
        // B is unmodified but holds neither the mover's baseline NOR its own
        // recorded baseline, so it cannot be assumed merely behind.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("OLD", agreedAt = 2_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("DRIFT")),
                baseline = mapOf(path to base("LEGACY", agreedAt = 1_000)),
            ),
        )
        assertEquals(FileState.CONFLICT, plan.byPath(path)!!.state)
    }

    @Test
    fun sameTimestampDifferentBaselinesConflictRegardlessOfOrder() {
        // A carries NEW with baseline X@2000; B carries X with baseline Y@2000.
        // Two different hashes claim the same agreement generation, so
        // neither is provably the shared baseline. The verdict must not
        // depend on which manifest was listed first.
        val a = manifest(
            "A",
            files = mapOf(path to rec("NEW", mtime = 5_000)),
            baseline = mapOf(path to base("X", agreedAt = 2_000)),
        )
        val b = manifest(
            "B",
            files = mapOf(path to rec("X")),
            baseline = mapOf(path to base("Y", agreedAt = 2_000)),
        )
        for (manifests in listOf(listOf(a, b), listOf(b, a))) {
            val file = Planner.plan(manifests).byPath(path)!!
            assertEquals(FileState.CONFLICT, file.state)
        }
    }

    @Test
    fun sameTimestampBaselineConflictBlocksProvableForward() {
        // C lacks the file but reports Y@2000 while A reports X@2000 as its
        // baseline. A holding NEW looks like a forward edit from X, but the
        // tied Y record means X is not provably the agreed version.
        val a = manifest(
            "A",
            files = mapOf(path to rec("NEW", mtime = 5_000)),
            baseline = mapOf(path to base("X", agreedAt = 2_000)),
        )
        val c = manifest("C", baseline = mapOf(path to base("Y", agreedAt = 2_000)))
        val forward = Planner.plan(listOf(a, c)).byPath(path)!!
        val reversed = Planner.plan(listOf(c, a)).byPath(path)!!
        assertEquals(FileState.CONFLICT, forward.state)
        assertEquals(FileState.CONFLICT, reversed.state)
        assertEquals(forward.winner?.sha256, reversed.winner?.sha256)
        assertEquals(forward.needsUserChoice, reversed.needsUserChoice)
    }

    @Test
    fun sameTimestampDeletedAndLiveBaselinesAreOrderIndependent() {
        // No device holds the file. A says the group agreed on X and then
        // deleted it; B says the group agreed on Y and never deleted it.
        // Whether the path is "deleted" or "lost" is unanswerable, so it must
        // not be decided by which record happened to come first.
        val a = manifest("A", baseline = mapOf(path to base("X", agreedAt = 2_000, deleted = true)))
        val b = manifest("B", baseline = mapOf(path to base("Y", agreedAt = 2_000)))
        fun verdict(manifests: List<DeviceManifest>): Pair<FileState, String?> {
            val file = Planner.plan(manifests).byPath(path)!!
            return file.state to file.delete?.lastSha256
        }
        assertEquals(verdict(listOf(a, b)), verdict(listOf(b, a)))
        assertEquals(FileState.MISSING to null, verdict(listOf(a, b)))
    }

    @Test
    fun ambiguousBaselineDeviceStatesDoNotDependOnManifestOrder() {
        // Same contradictory pair as above, but both devices hold content.
        // Device labels must come from each device's own baseline, not from
        // whichever "newest" baseline the planner happened to read first.
        val a = manifest(
            "A",
            files = mapOf(path to rec("NEW", mtime = 5_000)),
            baseline = mapOf(path to base("X", agreedAt = 2_000)),
        )
        val b = manifest(
            "B",
            files = mapOf(path to rec("Y")),
            baseline = mapOf(path to base("Y", agreedAt = 2_000)),
        )
        fun statuses(manifests: List<DeviceManifest>): Map<String, DeviceFileStatus> =
            Planner.plan(manifests).byPath(path)!!.devices
                .associate { it.deviceId to it.status }
        assertEquals(statuses(listOf(a, b)), statuses(listOf(b, a)))
        // A edited away from its own baseline; B still holds its own.
        assertEquals(DeviceFileStatus.MODIFIED, statuses(listOf(a, b))["A"])
        assertEquals(DeviceFileStatus.IN_SYNC, statuses(listOf(a, b))["B"])
        // The device list itself is ordered too, so the whole resolution —
        // not merely its verdict — is identical across input orders.
        assertEquals(
            Planner.plan(listOf(a, b)).byPath(path)!!.devices.map { it.deviceId },
            Planner.plan(listOf(b, a)).byPath(path)!!.devices.map { it.deviceId },
        )
    }

    @Test
    fun candidateDeviceNamesStayPairedWithTheirIds() {
        // Device "a1" is named "zeta" and "b2" is named "alpha". Sorting the
        // id list and the name list separately puts "alpha" first in both
        // lists, which would report a1 as "alpha".
        val plan = plan(
            manifest("a1", name = "zeta", files = mapOf(path to rec("X"))),
            manifest("b2", name = "alpha", files = mapOf(path to rec("X"))),
        )
        val candidate = plan.byPath(path)!!.candidates.single()
        assertEquals(listOf("a1", "b2"), candidate.deviceIds)
        assertEquals(listOf("zeta", "alpha"), candidate.deviceNames)
    }

    @Test
    fun excludedPathsFromPeerManifestsNeverEnterThePlan() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(
                    "user.yaml" to rec("X"),
                    "build/flypy.bin" to rec("X"),
                    "flypy.userdb/CURRENT" to rec("X"),
                    "state.schema.yaml" to rec("X"),
                ),
            ),
            manifest("B"),
        )
        assertNull(plan.byPath("user.yaml"))
        assertNull(plan.byPath("build/flypy.bin"))
        assertNull(plan.byPath("flypy.userdb/CURRENT"))
        assertNotNull("ordinary files still sync", plan.byPath("state.schema.yaml"))
    }

    @Test
    fun provableForwardEditSurvivesAgreedContentMissingEverywhere() {
        // No device holds Y any more, but A proves it moved on from Y itself.
        // That is a real supersession, so the edit may fill the others instead
        // of stopping for a manual decision.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("Y", agreedAt = 2_000)),
            ),
            manifest("B"),
        )
        val file = plan.byPath(path)!!
        assertEquals("NEW", file.winner?.sha256)
        assertFalse(file.needsUserChoice)
        assertTrue(file.devices.first { it.deviceId == "B" }.needsContent)
    }

    @Test
    fun agreedContentMissingEverywhereStopsForUser() {
        // Baseline says Y was agreed, but no device holds Y any more: A edited
        // from X, B still holds X, C lost its copy of Y. Rolling back to A
        // would destroy Y silently, so the planner must stop.
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW", mtime = 5_000)),
                baseline = mapOf(path to base("X", agreedAt = 1_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("X")),
                baseline = mapOf(path to base("X", agreedAt = 1_000)),
            ),
            manifest("C", baseline = mapOf(path to base("Y", agreedAt = 2_000))),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.MISSING, file.state)
        assertNull(file.winner)
        assertTrue(file.needsUserChoice)
        assertEquals("最新已确认的版本在所有可达设备上都不存在", file.reason)
    }

    @Test
    fun allAbsentWithBaselineIsMissing() {
        val plan = plan(
            manifest("A", baseline = mapOf(path to base("OLD"))),
            manifest("B", baseline = mapOf(path to base("OLD"))),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.MISSING, file.state)
        assertNull(file.winner)
        assertTrue(file.needsUserChoice)
    }

    @Test
    fun behindDeviceFastForwardsFromNewestBaseline() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW")),
                baseline = mapOf(path to base("NEW", agreedAt = 2_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("OLD")),
                baseline = mapOf(path to base("OLD", agreedAt = 1_000)),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.PENDING, file.state)
        assertEquals("NEW", file.winner?.sha256)
        val b = file.devices.first { it.deviceId == "B" }
        assertEquals(DeviceFileStatus.BEHIND, b.status)
        assertTrue(b.needsContent)
    }

    @Test
    fun divergentBaselinesWithoutWinnerConflict() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("X")),
                baseline = mapOf(path to base("X", agreedAt = 1_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("Y")),
                baseline = mapOf(path to base("Y", agreedAt = 1_000)),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.CONFLICT, file.state)
    }

    @Test
    fun joinedDeviceWithMatchingContentAdoptsBaseline() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("X")),
                baseline = mapOf(path to base("X")),
            ),
            manifest("B", files = mapOf(path to rec("X"))),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.SYNCED, file.state)
        assertFalse(file.devices.first { it.deviceId == "B" }.needsContent)
    }

    @Test
    fun joinedDeviceWithDifferentContentConflicts() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("X")),
                baseline = mapOf(path to base("X")),
            ),
            manifest("B", files = mapOf(path to rec("Z"))),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.CONFLICT, file.state)
    }

    @Test
    fun threeDevicesTwoModifiedSameContentFastForwardToThird() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW")),
                baseline = mapOf(path to base("OLD", agreedAt = 1_000)),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("NEW")),
                baseline = mapOf(path to base("OLD", agreedAt = 1_000)),
            ),
            manifest(
                "C",
                files = mapOf(path to rec("OLD")),
                baseline = mapOf(path to base("OLD", agreedAt = 1_000)),
            ),
        )
        val file = plan.byPath(path)!!
        assertEquals(FileState.PENDING, file.state)
        assertEquals("NEW", file.winner?.sha256)
        assertTrue(file.devices.first { it.deviceId == "C" }.needsContent)
    }

    @Test
    fun threeDevicesTwoModifiedDifferentContentConflict() {
        val plan = plan(
            manifest(
                "A",
                files = mapOf(path to rec("NEW_A", mtime = 5_000)),
                baseline = mapOf(path to base("OLD")),
            ),
            manifest(
                "B",
                files = mapOf(path to rec("NEW_B", mtime = 1_000)),
                baseline = mapOf(path to base("OLD")),
            ),
            manifest(
                "C",
                files = mapOf(path to rec("OLD")),
                baseline = mapOf(path to base("OLD")),
            ),
        )
        assertEquals(FileState.CONFLICT, plan.byPath(path)!!.state)
    }

    @Test
    fun ignoredPathsAreSkipped() {
        val plan = Planner.plan(
            listOf(
                manifest("A", files = mapOf(path to rec("X"))),
                manifest("B"),
            ),
            ignoredPaths = setOf(path),
        )
        assertNull(plan.byPath(path))
    }

    @Test
    fun conflictDefaultRespectsTieWindow() {
        val same = ConflictResolver.candidates(
            listOf(
                candidate("A", 1_000),
                candidate("B", 3_001),
            )
        )
        assertEquals("B", ConflictResolver.defaultWinner(same)?.sha256)
        val tie = ConflictResolver.candidates(
            listOf(
                candidate("A", 1_000),
                candidate("B", 3_000),
            )
        )
        assertNull(ConflictResolver.defaultWinner(tie))
    }

    private fun plan(vararg manifests: DeviceManifest) =
        Planner.plan(manifests.toList())

    private fun manifest(
        id: String,
        name: String = id,
        files: Map<String, FileRecord> = emptyMap(),
        tombstones: Map<String, Tombstone> = emptyMap(),
        baseline: Map<String, BaselineEntry> = emptyMap(),
    ) = DeviceManifest(
        deviceId = id,
        deviceName = name,
        files = files,
        tombstones = tombstones,
        baseline = baseline,
    )

    private fun rec(sha: String, mtime: Long = 1_000) =
        FileRecord(sha256 = sha, size = 10, mtime = mtime)

    private fun base(
        sha: String,
        agreedAt: Long = 1_000,
        deleted: Boolean = false,
    ) = BaselineEntry(
        sha256 = sha,
        size = 10,
        mtime = 1_000,
        agreedAt = agreedAt,
        deleted = deleted,
    )

    private fun tomb(sha: String, at: Long = 900) = Tombstone(deletedAt = at, lastSha256 = sha)

    private fun candidate(sha: String, mtime: Long) = org.fcitx.fcitx5.android.lib.sync.plan
        .VersionCandidate(
            sha256 = sha,
            size = 10,
            mtime = mtime,
            deviceIds = listOf(sha),
            deviceNames = listOf(sha),
        )
}
