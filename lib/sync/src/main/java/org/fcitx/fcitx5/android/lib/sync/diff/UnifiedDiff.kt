/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.diff

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Line diff used only for display. It never feeds a merge: the sync model
 * resolves conflicts per whole file, so this code cannot corrupt data even if
 * the diff is imperfect.
 *
 * Myers' O(ND) algorithm is capped at [MAX_EDIT_DISTANCE]; for files that
 * differ too much the caller gets [Result.TooComplex] and should show a
 * summary instead of a wall of red.
 */
object UnifiedDiff {

    const val MAX_BYTES = 200 * 1024
    const val MAX_LINES = 10_000
    const val MAX_EDIT_DISTANCE = 1_500
    const val CONTEXT_LINES = 3

    sealed interface Result {
        data class Text(
            val hunks: List<Hunk>,
            val added: Int,
            val removed: Int,
            val oldLineCount: Int,
            val newLineCount: Int,
        ) : Result

        data object Identical : Result

        data object Binary : Result

        data class TooLarge(
            val oldSize: Int,
            val newSize: Int,
            val oldLines: Int,
            val newLines: Int,
        ) : Result

        data class TooComplex(
            val oldLines: Int,
            val newLines: Int,
        ) : Result
    }

    data class Hunk(
        val oldStart: Int,
        val oldCount: Int,
        val newStart: Int,
        val newCount: Int,
        val lines: List<Line>,
    )

    sealed interface Line {
        data class Context(val oldNo: Int, val newNo: Int, val text: String) : Line
        data class Added(val newNo: Int, val text: String) : Line
        data class Removed(val oldNo: Int, val text: String) : Line
    }

    fun diff(oldBytes: ByteArray, newBytes: ByteArray): Result {
        if (oldBytes.size > MAX_BYTES || newBytes.size > MAX_BYTES) {
            return Result.TooLarge(
                oldSize = oldBytes.size,
                newSize = newBytes.size,
                oldLines = -1,
                newLines = -1,
            )
        }
        if (oldBytes.isBinary() || newBytes.isBinary()) return Result.Binary
        val oldText = decodeUtf8(oldBytes) ?: return Result.Binary
        val newText = decodeUtf8(newBytes) ?: return Result.Binary
        return diff(oldText, newText)
    }

    fun diff(oldText: String, newText: String): Result {
        val oldNormalized = oldText.removePrefix("﻿")
        val newNormalized = newText.removePrefix("﻿")
        // The byte entry point caps by UTF-8 size; this entry point has to
        // agree, or a >200 KB single-line file would render as a diff (one
        // line stays under MAX_LINES) instead of degrading to TooLarge.
        val oldSize = utf8Length(oldNormalized)
        val newSize = utf8Length(newNormalized)
        if (oldSize > MAX_BYTES || newSize > MAX_BYTES) {
            // Oversize is reported before equality: the caller asked for a
            // diff of two files that are too big to diff, and "identical" is
            // not a size-independent answer.
            return Result.TooLarge(
                oldSize = oldSize,
                newSize = newSize,
                oldLines = -1,
                newLines = -1,
            )
        }
        if (oldNormalized == newNormalized) return Result.Identical
        val oldLines = splitLines(oldNormalized)
        val newLines = splitLines(newNormalized)
        if (oldLines.size > MAX_LINES || newLines.size > MAX_LINES) {
            return Result.TooLarge(
                oldSize = oldSize,
                newSize = newSize,
                oldLines = oldLines.size,
                newLines = newLines.size,
            )
        }
        val edits = computeEdits(oldLines, newLines, MAX_EDIT_DISTANCE)
            ?: return Result.TooComplex(oldLines.size, newLines.size)
        val lines = buildLines(edits, oldLines, newLines)
        val hunks = buildHunks(lines)
        if (hunks.isEmpty()) return Result.Identical
        return Result.Text(
            hunks = hunks,
            added = lines.count { it is Line.Added },
            removed = lines.count { it is Line.Removed },
            oldLineCount = oldLines.size,
            newLineCount = newLines.size,
        )
    }

    private enum class EditType { EQUAL, INSERT, DELETE }

    private data class Edit(val type: EditType, val oldIndex: Int, val newIndex: Int)

    private fun computeEdits(a: List<String>, b: List<String>, maxD: Int): List<Edit>? {
        var prefix = 0
        while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) prefix++
        var suffix = 0
        while (suffix < a.size - prefix && suffix < b.size - prefix &&
            a[a.size - 1 - suffix] == b[b.size - 1 - suffix]
        ) {
            suffix++
        }
        val aMid = a.subList(prefix, a.size - suffix)
        val bMid = b.subList(prefix, b.size - suffix)
        val mid = when {
            aMid.isEmpty() -> List(bMid.size) { Edit(EditType.INSERT, 0, it) }
            bMid.isEmpty() -> List(aMid.size) { Edit(EditType.DELETE, it, 0) }
            else -> myers(aMid, bMid, maxD) ?: return null
        }
        val result = ArrayList<Edit>(prefix + suffix + mid.size)
        for (i in 0 until prefix) result += Edit(EditType.EQUAL, i, i)
        for (edit in mid) {
            result += Edit(
                edit.type,
                edit.oldIndex + prefix,
                edit.newIndex + prefix,
            )
        }
        for (i in 0 until suffix) {
            result += Edit(EditType.EQUAL, a.size - suffix + i, b.size - suffix + i)
        }
        return result
    }

    private fun myers(a: List<String>, b: List<String>, maxD: Int): List<Edit>? {
        val n = a.size
        val m = b.size
        if (n == 0) return List(m) { Edit(EditType.INSERT, 0, it) }
        if (m == 0) return List(n) { Edit(EditType.DELETE, it, 0) }
        val max = n + m
        val limit = minOf(maxD, max)
        val offset = max + 1
        val v = IntArray(2 * max + 3)
        val trace = ArrayList<IntArray>(limit + 1)
        var foundD = -1

        for (d in 0..limit) {
            // Snapshot only the band [-d, d]; copying the full V each round
            // would use O(D * (N+M)) memory for no reason.
            trace += IntArray(2 * d + 1) { i -> v[offset - d + i] }
            var k = -d
            while (k <= d) {
                var x = if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) {
                    v[offset + k + 1]
                } else {
                    v[offset + k - 1] + 1
                }
                var y = x - k
                while (x < n && y < m && a[x] == b[y]) {
                    x++
                    y++
                }
                v[offset + k] = x
                if (x >= n && y >= m) {
                    foundD = d
                    break
                }
                k += 2
            }
            if (foundD >= 0) break
        }
        if (foundD < 0) return null

        val reversed = ArrayList<Edit>(n + m)
        var x = n
        var y = m
        for (d in foundD downTo 0) {
            val snap = trace[d]
            fun vAt(k: Int): Int = snap[k + d]
            if (d == 0) {
                while (x > 0 && y > 0) {
                    reversed += Edit(EditType.EQUAL, x - 1, y - 1)
                    x--
                    y--
                }
                break
            }
            val k = x - y
            val prevK = if (k == -d || (k != d && vAt(k - 1) < vAt(k + 1))) {
                k + 1
            } else {
                k - 1
            }
            val prevX = vAt(prevK)
            val prevY = prevX - prevK
            while (x > prevX && y > prevY) {
                reversed += Edit(EditType.EQUAL, x - 1, y - 1)
                x--
                y--
            }
            if (x == prevX) {
                reversed += Edit(EditType.INSERT, x, y - 1)
                y--
            } else {
                reversed += Edit(EditType.DELETE, x - 1, y)
                x--
            }
        }
        return reversed.asReversed()
    }

    private fun buildLines(
        edits: List<Edit>,
        oldLines: List<String>,
        newLines: List<String>,
    ): List<Line> {
        val lines = ArrayList<Line>(edits.size)
        for (edit in edits) {
            when (edit.type) {
                EditType.EQUAL -> lines += Line.Context(
                    oldNo = edit.oldIndex + 1,
                    newNo = edit.newIndex + 1,
                    text = oldLines[edit.oldIndex],
                )

                EditType.DELETE -> lines += Line.Removed(
                    oldNo = edit.oldIndex + 1,
                    text = oldLines[edit.oldIndex],
                )

                EditType.INSERT -> lines += Line.Added(
                    newNo = edit.newIndex + 1,
                    text = newLines[edit.newIndex],
                )
            }
        }
        return lines
    }

    private fun buildHunks(lines: List<Line>): List<Hunk> {
        val changeIndices = lines.indices.filter { lines[it] !is Line.Context }
        if (changeIndices.isEmpty()) return emptyList()
        val hunks = ArrayList<Hunk>()
        var i = 0
        while (i < changeIndices.size) {
            var j = i
            while (j + 1 < changeIndices.size &&
                changeIndices[j + 1] - changeIndices[j] <= 2 * CONTEXT_LINES + 1
            ) {
                j++
            }
            val from = maxOf(0, changeIndices[i] - CONTEXT_LINES)
            val to = minOf(lines.size - 1, changeIndices[j] + CONTEXT_LINES)
            hunks += toHunk(lines.subList(from, to + 1))
            i = j + 1
        }
        return hunks
    }

    private fun toHunk(lines: List<Line>): Hunk {
        val oldNumbers = lines.mapNotNull {
            when (it) {
                is Line.Context -> it.oldNo
                is Line.Removed -> it.oldNo
                is Line.Added -> null
            }
        }
        val newNumbers = lines.mapNotNull {
            when (it) {
                is Line.Context -> it.newNo
                is Line.Added -> it.newNo
                is Line.Removed -> null
            }
        }
        return Hunk(
            oldStart = oldNumbers.firstOrNull() ?: 0,
            oldCount = oldNumbers.size,
            newStart = newNumbers.firstOrNull() ?: 0,
            newCount = newNumbers.size,
            lines = lines,
        )
    }

    private fun utf8Length(text: String): Int = text.toByteArray(StandardCharsets.UTF_8).size

    private fun splitLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val lines = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            if (text[i] == '\n') {
                var end = i
                if (end > start && text[end - 1] == '\r') end--
                lines += text.substring(start, end)
                start = i + 1
            }
            i++
        }
        if (start < text.length) lines += text.substring(start)
        return lines
    }

    private fun decodeUtf8(bytes: ByteArray): String? {
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /**
     * Inputs are already capped at [MAX_BYTES] here, so scanning the whole
     * buffer costs little. Stopping at the first 8 KB would miss a NUL later
     * in the file and render binary content as text.
     */
    private fun ByteArray.isBinary(): Boolean {
        for (byte in this) {
            if (byte == 0.toByte()) return true
        }
        return false
    }

    /** Plain unified rendering, used by tests and the debug log. */
    fun render(result: Result): String {
        if (result !is Result.Text) return result.toString()
        val out = StringBuilder()
        for (hunk in result.hunks) {
            out.append("@@ -").append(hunk.oldStart).append(',')
                .append(hunk.oldCount).append(" +").append(hunk.newStart)
                .append(',').append(hunk.newCount).append(" @@\n")
            for (line in hunk.lines) {
                when (line) {
                    is Line.Context -> out.append(' ').append(line.text).append('\n')
                    is Line.Added -> out.append('+').append(line.text).append('\n')
                    is Line.Removed -> out.append('-').append(line.text).append('\n')
                }
            }
        }
        return out.toString()
    }
}
