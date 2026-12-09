/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.SyncState
import org.fcitx.fcitx5.android.lib.sync.state.LocalStateUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalStateUpdaterTest {

    private val empty = SyncState.new(deviceId = "a", deviceName = "A")

    @Test
    fun firstScanNeverCreatesTombstones() {
        val scanned = mapOf("a.txt" to FileRecord("h", 1, 1))
        val next = LocalStateUpdater.apply(empty, scanned, now = 100, complete = true)
        assertEquals(scanned, next.local)
        assertTrue(next.tombstones.isEmpty())
    }

    @Test
    fun disappearanceCreatesTombstoneWithPreviousHash() {
        val previous = empty.copy(local = mapOf("a.txt" to FileRecord("h1", 1, 1)))
        val next = LocalStateUpdater.apply(previous, emptyMap(), now = 200, complete = true)
        assertTrue(next.local.isEmpty())
        assertEquals("h1", next.tombstones["a.txt"]!!.lastSha256)
        assertEquals(200, next.tombstones["a.txt"]!!.deletedAt)
    }

    @Test
    fun existingTombstoneIsNotDuplicated() {
        val previous = empty.copy(
            local = mapOf("a.txt" to FileRecord("h1", 1, 1)),
            tombstones = mapOf("a.txt" to org.fcitx.fcitx5.android.lib.sync.model.Tombstone(100, "h0")),
        )
        val next = LocalStateUpdater.apply(previous, emptyMap(), now = 200, complete = true)
        assertEquals(100, next.tombstones["a.txt"]!!.deletedAt)
    }

    @Test
    fun reappearingFileClearsTombstone() {
        val previous = empty.copy(
            tombstones = mapOf("a.txt" to org.fcitx.fcitx5.android.lib.sync.model.Tombstone(100, "h0")),
        )
        val scanned = mapOf("a.txt" to FileRecord("h2", 2, 2))
        val next = LocalStateUpdater.apply(previous, scanned, now = 300, complete = true)
        assertTrue(next.tombstones.isEmpty())
        assertEquals(scanned, next.local)
    }

    @Test
    fun incompleteScanDoesNotCreateTombstones() {
        val previous = empty.copy(local = mapOf("a.txt" to FileRecord("h1", 1, 1)))
        val next = LocalStateUpdater.apply(previous, emptyMap(), now = 200, complete = false)
        assertTrue(next.tombstones.isEmpty())
        assertEquals("h1", next.local["a.txt"]!!.sha256)
    }

    @Test
    fun incompleteScanStillAppliesVisibleChanges() {
        val previous = empty.copy(local = mapOf("a.txt" to FileRecord("h1", 1, 1)))
        val scanned = mapOf("a.txt" to FileRecord("h2", 2, 2))
        val next = LocalStateUpdater.apply(previous, scanned, now = 200, complete = false)
        assertEquals("h2", next.local["a.txt"]!!.sha256)
        assertTrue(next.tombstones.isEmpty())
    }

    @Test
    fun unrelatedTombstonesArePreserved() {
        val previous = empty.copy(
            tombstones = mapOf("other.txt" to org.fcitx.fcitx5.android.lib.sync.model.Tombstone(100, "h0")),
        )
        val next = LocalStateUpdater.apply(previous, mapOf("a.txt" to FileRecord("h", 1, 1)), now = 300, complete = true)
        assertTrue("other.txt" in next.tombstones)
    }
}
