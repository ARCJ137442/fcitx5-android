/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.scan.InvalidPathException
import org.fcitx.fcitx5.android.lib.sync.scan.PathGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PathGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun acceptsPlainRelativePaths() {
        assertEquals("a.txt", PathGuard.normalize("a.txt"))
        assertEquals("dir/a.txt", PathGuard.normalize("dir/a.txt"))
        assertEquals("dir/sub/a.txt", PathGuard.normalize("dir/sub/a.txt"))
        assertEquals("中文.txt", PathGuard.normalize("中文.txt"))
    }

    @Test(expected = InvalidPathException::class)
    fun rejectsParentTraversal() {
        PathGuard.normalize("../a.txt")
    }

    @Test(expected = InvalidPathException::class)
    fun rejectsNestedTraversal() {
        PathGuard.normalize("dir/../../a.txt")
    }

    @Test(expected = InvalidPathException::class)
    fun rejectsAbsolutePath() {
        PathGuard.normalize("/etc/passwd")
    }

    @Test(expected = InvalidPathException::class)
    fun rejectsEmptySegment() {
        PathGuard.normalize("dir//a.txt")
    }

    @Test(expected = InvalidPathException::class)
    fun rejectsBackslash() {
        PathGuard.normalize("dir\\a.txt")
    }

    @Test(expected = InvalidPathException::class)
    fun rejectsNul() {
        PathGuard.normalize("a\u0000b.txt")
    }

    @Test(expected = InvalidPathException::class)
    fun rejectsEmptyPath() {
        PathGuard.normalize("")
    }

    @Test
    fun resolveStaysInsideRoot() {
        val root = tmp.newFolder("rime")
        val inside = PathGuard.resolve(root, "sub/a.txt")
        assertEquals("a.txt", inside.name)
        assertEquals("sub", inside.parentFile!!.name)
        assertTrue(PathGuard.contains(root, inside))
    }

    @Test
    fun resolveRejectsEscapeEvenIfStringLooksRelative() {
        val root = tmp.newFolder("rime")
        assertFailsResolve(root, "../outside.txt")
        assertFailsResolve(root, "sub/../../outside.txt")
    }

    private fun assertFailsResolve(root: File, value: String) {
        try {
            PathGuard.resolve(root, value)
            throw AssertionError("expected rejection: $value")
        } catch (_: InvalidPathException) {
            // expected
        }
    }

    @Test
    fun containsRejectsSiblingWithCommonPrefix() {
        val root = tmp.newFolder("rime")
        val sibling = tmp.newFolder("rime2")
        assertFalse(PathGuard.contains(root, sibling))
    }
}
