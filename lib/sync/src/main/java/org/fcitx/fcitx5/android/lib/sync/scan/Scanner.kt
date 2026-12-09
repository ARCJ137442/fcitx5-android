/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.scan

import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import java.io.File

/**
 * Walks the Rime user directory and produces a manifest of file hashes.
 *
 * The scanner never follows symlinks: a link pointing outside the sync root
 * would let a peer read or overwrite arbitrary files through the transfer
 * path. Links are reported as excluded instead of silently ignored so the UI
 * can show why a file is not syncing.
 */
class Scanner(
    root: File,
    private val excludes: ExcludeRules = ExcludeRules.Default,
    private val hasher: (File) -> String = Hashing::sha256,
    // Injectable so the "directory replaced by a link" path is testable on
    // platforms where creating a link needs privileges.
    private val isSymlink: (File) -> Boolean = ::looksLikeSymlink,
) {

    // Canonicalize the root itself: Android exposes external storage through
    // paths such as /sdcard, and comparing a canonical child against a
    // non-canonical root would mark every file as a symlink.
    private val root: File = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }

    data class ExcludedEntry(
        val path: String,
        val directory: Boolean,
        val reason: String,
    )

    data class ScanError(
        val path: String,
        val reason: String,
    )

    /**
     * [complete] is false when any directory could not be listed. Deletion
     * detection must be skipped in that case: a file that is merely
     * unreadable would otherwise look deleted, and a group-wide delete
     * confirmation on a missing temporary mount is unrecoverable.
     */
    data class ScanResult(
        val files: Map<String, FileRecord>,
        val excluded: List<ExcludedEntry>,
        val complete: Boolean = true,
        val errors: List<ScanError> = emptyList(),
    ) {
        val totalBytes: Long get() = files.values.sumOf { it.size }
    }

    /**
     * @param cache previous scan result. Entries whose size and mtime are
     *   unchanged reuse the cached hash, which keeps repeated scans cheap for
     *   `flypy.txt` (~1 MB).
     * @param forceRehash ignore [cache]. Use this for a sync round: a writer
     *   may preserve both size and mtime, and a stale hash here would make
     *   the planner miss a real change.
     */
    fun scan(
        cache: Map<String, FileRecord> = emptyMap(),
        forceRehash: Boolean = false,
    ): ScanResult {
        val files = LinkedHashMap<String, FileRecord>()
        val excluded = ArrayList<ExcludedEntry>()
        val errors = ArrayList<ScanError>()
        if (!root.isDirectory) {
            errors += ScanError("", "同步根目录不存在或不可读")
            return ScanResult(files, excluded, complete = false, errors = errors)
        }
        walk(
            dir = root,
            prefix = "",
            out = files,
            excluded = excluded,
            errors = errors,
            cache = if (forceRehash) emptyMap() else cache,
            // Kept even under forceRehash: this is not a hash cache but the
            // record of which paths the previous scan actually saw.
            known = cache.keys,
        )
        return ScanResult(files, excluded, complete = errors.isEmpty(), errors = errors)
    }

    private fun walk(
        dir: File,
        prefix: String,
        out: MutableMap<String, FileRecord>,
        excluded: MutableList<ExcludedEntry>,
        errors: MutableList<ScanError>,
        cache: Map<String, FileRecord>,
        known: Set<String>,
    ) {
        val children = dir.listFiles()
        if (children == null) {
            errors += ScanError(prefix.ifEmpty { "." }, "目录无法列出")
            return
        }
        children.sortBy { it.name }
        for (child in children) {
            val name = child.name
            val relative = if (prefix.isEmpty()) name else "$prefix/$name"
            if (isSymlink(child)) {
                excluded += ExcludedEntry(relative, child.isDirectory, "符号链接不参与同步")
                // A skipped link hides everything below it. If this scan saw
                // paths under that name before — the directory was replaced by
                // a link, or a link now dangles so `isDirectory` is false —
                // treating the files as gone would tombstone live data. Report
                // it only in that case, so a link that was never synced does
                // not disable deletion detection for good.
                if (known.any { it.startsWith("$relative/") }) {
                    errors += ScanError(relative, "原本已扫描的目录改成了符号链接")
                }
                continue
            }
            when {
                child.isDirectory -> {
                    if (excludes.isExcludedDirectory(name)) {
                        excluded += ExcludedEntry(
                            relative, true, excludes.reason(relative, true)
                        )
                        continue
                    }
                    walk(child, relative, out, excluded, errors, cache, known)
                }

                child.isFile -> {
                    if (excludes.isExcludedFile(name)) {
                        excluded += ExcludedEntry(
                            relative, false, excludes.reason(relative, false)
                        )
                        continue
                    }
                    val size = child.length()
                    val mtime = child.lastModified()
                    val cached = cache[relative]
                    val sha = if (cached != null && cached.size == size && cached.mtime == mtime) {
                        cached.sha256
                    } else {
                        hasher(child)
                    }
                    out[relative] = FileRecord(sha256 = sha, size = size, mtime = mtime)
                }

                else -> {
                    // Sockets, FIFOs and other special files are not syncable.
                }
            }
        }
    }

    private companion object {
        fun looksLikeSymlink(file: File): Boolean = runCatching {
            file.canonicalPath != file.absolutePath
        }.getOrDefault(true)
    }
}
