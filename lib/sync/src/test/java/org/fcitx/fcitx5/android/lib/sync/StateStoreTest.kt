/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.model.BaselineEntry
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.PeerRecord
import org.fcitx.fcitx5.android.lib.sync.model.SyncState
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone
import org.fcitx.fcitx5.android.lib.sync.state.StateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StateStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun missingStateIsReportedAsMissing() {
        val store = StateStore(File(tmp.root, "state.json"))
        assertEquals(StateStore.StateLoadResult.Missing, store.load())
    }

    @Test
    fun roundTripsAllSections() {
        val state = SyncState(
            schema = SyncState.SCHEMA_VERSION,
            groupId = "RIME-7F3A-2C9B",
            deviceId = "device-a",
            deviceName = "平板",
            baseline = mapOf(
                "custom_phrase.txt" to BaselineEntry("abc", 12, 1_000, 1_000),
                "old.txt" to BaselineEntry("def", 3, 900, 1_000, deleted = true),
            ),
            local = mapOf("custom_phrase.txt" to FileRecord("abc", 12, 1_000)),
            tombstones = mapOf("old.txt" to Tombstone(1_000, "def")),
            peers = mapOf(
                "device-b" to PeerRecord("device-b", "手机", 1_000, "192.168.1.23:45871")
            ),
        )
        val store = StateStore(File(tmp.root, "state.json"))
        // The atomic rename fallback exists only for JVM tests on Windows.
        store.save(state, allowNonAtomicFallback = true)

        val loaded = store.load()
        assertTrue(loaded is StateStore.StateLoadResult.Loaded)
        assertEquals(state, (loaded as StateStore.StateLoadResult.Loaded).state)
    }

    @Test
    fun overwritesPreviousState() {
        val store = StateStore(File(tmp.root, "state.json"))
        store.save(SyncState.new(deviceId = "a", deviceName = "A"), allowNonAtomicFallback = true)
        store.save(
            SyncState.new(deviceId = "a", deviceName = "A", groupId = "G"),
            allowNonAtomicFallback = true,
        )
        val loaded = store.load() as StateStore.StateLoadResult.Loaded
        assertEquals("G", loaded.state.groupId)
    }

    @Test
    fun corruptJsonIsReportedAndCanBeQuarantined() {
        val file = File(tmp.root, "state.json")
        file.writeText("{not json")
        val store = StateStore(file)

        val loaded = store.load()
        assertTrue(loaded is StateStore.StateLoadResult.Corrupt)
        assertNotNull(store.quarantineCorrupt())
        assertNull(store.load() as? StateStore.StateLoadResult.Loaded)
        assertTrue(file.exists().not())
    }

    @Test
    fun unsupportedSchemaIsRejected() {
        val file = File(tmp.root, "state.json")
        file.writeText("""{"schema":99,"deviceId":"a","deviceName":"A"}""")
        val result = StateStore(file).load()
        assertTrue(result is StateStore.StateLoadResult.Corrupt)
        assertTrue((result as StateStore.StateLoadResult.Corrupt).reason.contains("schema"))
    }
}
