/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.diff.UnifiedDiff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedDiffTest {

    @Test
    fun identicalTextIsIdentical() {
        assertEquals(UnifiedDiff.Result.Identical, UnifiedDiff.diff("a\nb\n", "a\nb\n"))
    }

    @Test
    fun changedLineProducesOneHunk() {
        val result = UnifiedDiff.diff("a\nb\nc\n", "a\nB\nc\n") as UnifiedDiff.Result.Text
        assertEquals(1, result.added)
        assertEquals(1, result.removed)
        assertEquals(1, result.hunks.size)
        val rendered = UnifiedDiff.render(result)
        assertTrue(rendered.contains("-b"))
        assertTrue(rendered.contains("+B"))
        assertTrue(rendered.contains("@@ -1,3 +1,3 @@"))
    }

    @Test
    fun insertionAtBeginning() {
        val result = UnifiedDiff.diff("b\n", "a\nb\n") as UnifiedDiff.Result.Text
        assertEquals(1, result.added)
        assertEquals(0, result.removed)
    }

    @Test
    fun deletionAtEnd() {
        val result = UnifiedDiff.diff("a\nb\n", "a\n") as UnifiedDiff.Result.Text
        assertEquals(0, result.added)
        assertEquals(1, result.removed)
    }

    @Test
    fun crlfIsNormalizedForDisplay() {
        val result = UnifiedDiff.diff("a\r\nb\r\n", "a\r\nB\r\n") as UnifiedDiff.Result.Text
        val removed = result.hunks.flatMap { it.lines }
            .filterIsInstance<UnifiedDiff.Line.Removed>()
            .single()
        assertEquals("b", removed.text)
    }

    @Test
    fun trailingNewlineIsNotAnExtraLine() {
        // Display-only diff: splitLines drops the terminator, so "a\n" and "a"
        // compare equal. Raw hashes still distinguish them for sync.
        assertEquals(UnifiedDiff.Result.Identical, UnifiedDiff.diff("a\n", "a"))
    }

    @Test
    fun nulByteIsBinary() {
        assertEquals(
            UnifiedDiff.Result.Binary,
            UnifiedDiff.diff(byteArrayOf(0), byteArrayOf(1))
        )
    }

    @Test
    fun oversizeInputIsRejected() {
        val big = ByteArray(UnifiedDiff.MAX_BYTES + 1) { 'a'.code.toByte() }
        val result = UnifiedDiff.diff(big, "small".toByteArray())
        assertTrue(result is UnifiedDiff.Result.TooLarge)
    }

    @Test
    fun oversizeSingleLineTextIsRejectedOnTheTextEntryPoint() {
        // One line stays under MAX_LINES, so only the byte cap can catch it;
        // the byte and text entry points must not disagree.
        val big = "a".repeat(UnifiedDiff.MAX_BYTES + 1)
        val result = UnifiedDiff.diff(big, "small")
        assertTrue(result is UnifiedDiff.Result.TooLarge)
    }

    @Test
    fun oversizeIdenticalTextIsStillReportedAsTooLarge() {
        // Equality must not short-circuit the size guard: the caller needs to
        // learn these files are too big to diff, not that they match.
        val big = "a".repeat(UnifiedDiff.MAX_BYTES + 1)
        assertTrue(UnifiedDiff.diff(big, big) is UnifiedDiff.Result.TooLarge)
    }

    @Test
    fun oversizeMultibyteTextReportsUtf8Bytes() {
        // A char-count would report roughly a third of the real size, which
        // the summary UI shows to the user.
        val line = "哈".repeat(UnifiedDiff.MAX_BYTES / 3 + 10)
        val result = UnifiedDiff.diff(line, "small")
        assertTrue(result is UnifiedDiff.Result.TooLarge)
        val tooLarge = result as UnifiedDiff.Result.TooLarge
        assertTrue(tooLarge.oldSize > UnifiedDiff.MAX_BYTES)
    }

    @Test
    fun tooManyEditsIsRejectedInsteadOfHanging() {
        val old = List(2_000) { "a$it" }.joinToString("\n")
        val new = List(2_000) { "b$it" }.joinToString("\n")
        val result = UnifiedDiff.diff(old, new)
        assertTrue(result is UnifiedDiff.Result.TooComplex)
    }

    @Test
    fun emptyOldFileShowsOnlyAdditions() {
        val result = UnifiedDiff.diff("", "a\nb\n") as UnifiedDiff.Result.Text
        assertEquals(2, result.added)
        assertEquals(0, result.removed)
        assertEquals(0, result.oldLineCount)
        assertEquals(2, result.newLineCount)
    }
}
