/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.state.AtomicFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AtomicFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun writesNewFile() {
        val target = File(tmp.root, "a.txt")
        AtomicFiles.write(target, "hello".toByteArray(), allowNonAtomicFallback = true)
        assertEquals("hello", target.readText())
    }

    @Test
    fun overwritesExistingFile() {
        val target = File(tmp.root, "a.txt").apply { writeText("old") }
        AtomicFiles.write(target, "new".toByteArray(), allowNonAtomicFallback = true)
        assertEquals("new", target.readText())
    }

    @Test
    fun createsParentDirectories() {
        val target = File(tmp.root, "sub/dir/a.txt")
        AtomicFiles.write(target, "x".toByteArray(), allowNonAtomicFallback = true)
        assertTrue(target.exists())
    }

    @Test
    fun leavesNoTempFilesBehind() {
        val target = File(tmp.root, "a.txt")
        AtomicFiles.write(target, "x".toByteArray(), allowNonAtomicFallback = true)
        val leftovers = tmp.root.listFiles()!!.filter { it.name.contains(".tmp") || it.name.endsWith(".bak") }
        assertTrue("unexpected leftovers: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun strictModeKeepsTempFileWhenRenameFails() {
        // Force the commit rename to fail so the strict branch is exercised on
        // every platform. The previous approach (a target whose parent is a
        // regular file) failed earlier, at temp-file creation, and never
        // reached this branch.
        val target = File(tmp.root, "a.txt").apply { writeText("old") }
        try {
            AtomicFiles.write(target, "payload".toByteArray(), false, rename = { _, _ -> false })
            throw AssertionError("expected IOException")
        } catch (e: IOException) {
            val kept = File(tmp.root, ".a.txt.rimelansync.tmp")
            assertTrue("temp file must be kept for recovery", kept.exists())
            assertEquals("payload", kept.readText())
            assertTrue("message must name the kept temp file", e.message!!.contains(kept.path))
            assertEquals("the old content must survive a failed commit", "old", target.readText())
        }
    }

    @Test
    fun fallbackReplacesContentWhenRenameFails() {
        val target = File(tmp.root, "a.txt").apply { writeText("old") }
        AtomicFiles.write(target, "payload".toByteArray(), true, rename = { _, _ -> false })
        assertEquals("payload", target.readText())
        assertFalse(File(tmp.root, ".a.txt.rimelansync.tmp").exists())
    }

    @Test
    fun parentThatIsNotADirectoryIsRejected() {
        val blocker = File(tmp.root, "not-a-dir").apply { writeText("x") }
        val target = File(blocker, "a.txt")
        try {
            AtomicFiles.write(target, "payload".toByteArray())
            throw AssertionError("expected IOException")
        } catch (_: IOException) {
            assertFalse(target.exists())
            assertEquals("x", blocker.readText())
        }
    }

    @Test
    fun strictModeStillWritesWhenRenameWorks() {
        // On Linux/Android rename-onto-existing is atomic; on Windows the
        // strict path throws only for an existing target. Either outcome must
        // leave readable content, never a truncated file.
        val target = File(tmp.root, "a.txt")
        try {
            AtomicFiles.write(target, "x".toByteArray())
            assertEquals("x", target.readText())
        } catch (_: IOException) {
            assertFalse(target.exists())
        }
    }
}
