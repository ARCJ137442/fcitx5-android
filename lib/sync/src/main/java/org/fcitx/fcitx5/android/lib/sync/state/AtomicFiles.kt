/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.state

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Writes a file so a crash leaves either the old content or the new content,
 * never a truncated one.
 *
 * On Linux (Android) `renameTo` onto an existing file is atomic, so the write
 * is a single rename after `fd.sync()`. Windows cannot rename onto an existing
 * file; [allowNonAtomicFallback] exists only so JVM unit tests can run there.
 * Production callers must leave it false and treat a failed rename as an
 * error, because the fallback temporarily leaves the target missing.
 */
object AtomicFiles {

    fun write(target: File, bytes: ByteArray, allowNonAtomicFallback: Boolean = false) =
        write(target, bytes, allowNonAtomicFallback, rename = File::renameTo)

    /**
     * Seam for tests: the commit rename is injected so the failure branch can be
     * exercised on every platform, including ones where a real rename onto an
     * existing file succeeds. Production callers use [write].
     */
    internal fun write(
        target: File,
        bytes: ByteArray,
        allowNonAtomicFallback: Boolean,
        rename: (File, File) -> Boolean,
    ) {
        val dir = target.parentFile
            ?: throw IOException("target has no parent directory: $target")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("cannot create directory: $dir")
        }
        val tmp = File(dir, ".${target.name}.rimelansync.tmp")
        var committed = false
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!rename(tmp, target)) {
                if (!allowNonAtomicFallback) {
                    // Keep the temp file: the data is intact and the caller may
                    // be able to recover it, per plan §7.1.
                    throw IOException("atomic rename failed, kept $tmp")
                }
                replaceNonAtomic(tmp, target)
            }
            committed = true
        } finally {
            if (committed || allowNonAtomicFallback) {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun replaceNonAtomic(tmp: File, target: File) {
        val backup = File(target.parentFile, ".${target.name}.bak")
        backup.delete()
        if (target.exists() && !target.renameTo(backup)) {
            throw IOException("cannot move aside existing file: $target")
        }
        if (!tmp.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            throw IOException("cannot replace file: $target")
        }
        backup.delete()
    }
}
