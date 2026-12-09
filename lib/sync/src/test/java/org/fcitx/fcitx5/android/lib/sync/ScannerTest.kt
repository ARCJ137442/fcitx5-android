/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.scan.Hashing
import org.fcitx.fcitx5.android.lib.sync.scan.Scanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScannerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun scansNestedFilesAndHashesContent() {
        write("custom_phrase.txt", "测试同步@csyt#100\n")
        write("sub/schema.yaml", "name: test\n")
        write("empty.txt", "")

        val result = Scanner(tmp.root).scan()

        assertEquals(
            setOf("custom_phrase.txt", "sub/schema.yaml", "empty.txt"),
            result.files.keys
        )
        assertEquals(
            Hashing.sha256("测试同步@csyt#100\n".toByteArray()),
            result.files["custom_phrase.txt"]!!.sha256
        )
        assertEquals(
            Hashing.sha256(ByteArray(0)),
            result.files["empty.txt"]!!.sha256
        )
    }

    @Test
    fun excludesBuildUserdbSyncAndInstallationFiles() {
        write("keep.txt", "keep")
        write("build/flypy.bin", "binary")
        write("sync/state", "state")
        write("flypy.userdb/CURRENT", "leveldb")
        write("user.yaml", "last_build_time: 1")
        write("installation.yaml", "id: x")
        write("rime.lock", "")
        write(".rimelansync.tmp", "tmp")

        val result = Scanner(tmp.root).scan()

        assertEquals(setOf("keep.txt"), result.files.keys)
        val excludedPaths = result.excluded.map { it.path }.toSet()
        assertTrue("build" in excludedPaths)
        assertTrue("sync" in excludedPaths)
        assertTrue("flypy.userdb" in excludedPaths)
        assertTrue("user.yaml" in excludedPaths)
        assertTrue("installation.yaml" in excludedPaths)
        assertTrue("rime.lock" in excludedPaths)
        assertTrue(".rimelansync.tmp" in excludedPaths)
    }

    @Test
    fun reusesCachedHashWhenSizeAndMtimeMatch() {
        val file = write("flypy.txt", "content")
        val size = file.length()
        val mtime = file.lastModified()
        val fakeCache = mapOf(
            "flypy.txt" to FileRecord(sha256 = "deadbeef", size = size, mtime = mtime)
        )

        val result = Scanner(tmp.root).scan(cache = fakeCache)

        assertEquals("deadbeef", result.files["flypy.txt"]!!.sha256)
    }

    @Test
    fun rehashesWhenMtimeChanges() {
        val file = write("flypy.txt", "content")
        val old = FileRecord("deadbeef", file.length(), file.lastModified() - 10_000)
        val result = Scanner(tmp.root).scan(cache = mapOf("flypy.txt" to old))
        assertEquals(Hashing.sha256(file.readBytes()), result.files["flypy.txt"]!!.sha256)
    }

    @Test
    fun forceRehashIgnoresCache() {
        val file = write("flypy.txt", "content")
        val fake = FileRecord("deadbeef", file.length(), file.lastModified())
        val result = Scanner(tmp.root).scan(cache = mapOf("flypy.txt" to fake), forceRehash = true)
        assertEquals(Hashing.sha256(file.readBytes()), result.files["flypy.txt"]!!.sha256)
    }

    @Test
    fun resultIsSortedAndDeterministic() {
        write("b.txt", "b")
        write("a.txt", "a")
        val keys = Scanner(tmp.root).scan().files.keys.toList()
        assertEquals(listOf("a.txt", "b.txt"), keys)
    }

    @Test
    fun missingRootIsReportedAsIncomplete() {
        val result = Scanner(File(tmp.root, "nope")).scan()
        assertTrue(result.files.isEmpty())
        assertFalse(result.complete)
        assertEquals(1, result.errors.size)
        assertFalse(File(tmp.root, "nope").exists())
    }

    @Test
    fun normalScanIsComplete() {
        write("a.txt", "a")
        val result = Scanner(tmp.root).scan()
        assertTrue(result.complete)
        assertTrue(result.errors.isEmpty())
    }

    @Test
    fun directoryReplacedBySymlinkMakesScanIncomplete() {
        // Previously the scan saw dir/a.txt. Now `dir` is a link, so nothing
        // below it is observed; without this the file would look deleted and
        // the group would be told a live file was removed.
        write("dir/a.txt", "a")
        val previous = Scanner(tmp.root).scan()
        assertTrue(previous.complete)

        val linked = Scanner(tmp.root, isSymlink = { it.name == "dir" }).scan(previous.files)

        assertTrue("dir/a.txt" in previous.files.keys)
        assertFalse("a vanished subtree must not look like deletions", linked.complete)
        assertTrue(linked.errors.any { it.path == "dir" })
    }

    @Test
    fun danglingSymlinkOverFormerDirectoryMakesScanIncomplete() {
        // A link whose target is gone reports isDirectory=false, so the old
        // guard missed it. What matters is that the subtree under this name
        // was scanned before and is now unobservable.
        write("dir/a.txt", "a")
        val previous = Scanner(tmp.root).scan()
        assertTrue(previous.complete)

        val linked = Scanner(tmp.root, isSymlink = { it.name == "dir" }).scan(previous.files)

        assertFalse("a dangling link must not look like a delete", linked.complete)
        assertTrue(linked.errors.any { it.path == "dir" })
    }

    @Test
    fun symlinkThatWasNeverScannedKeepsScanComplete() {
        // A permanent link (e.g. a user's own shortcut) must not disable
        // deletion detection forever: only a directory whose contents used to
        // be scanned counts as lost visibility.
        write("keep.txt", "k")
        write("linkdir/sub.txt", "s")
        val result = Scanner(tmp.root, isSymlink = { it.name == "linkdir" }).scan()
        assertTrue(result.complete)
        assertTrue(result.errors.isEmpty())
        assertTrue("keep.txt" in result.files.keys)
        assertTrue("linkdir" in result.excluded.map { it.path })
    }

    private fun write(relative: String, content: String): File {
        val file = File(tmp.root, relative)
        file.parentFile!!.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        return file
    }
}
