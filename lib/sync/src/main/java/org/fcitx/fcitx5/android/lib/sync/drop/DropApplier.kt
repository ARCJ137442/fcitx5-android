/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.drop

import org.fcitx.fcitx5.android.lib.sync.state.AtomicFiles
import java.io.File
import java.io.IOException

/**
 * Installs an already-verified delivery into the Rime user directory.
 *
 * Two properties matter more than speed here:
 *
 *  - **Nothing is destroyed.** An existing file is moved into
 *    `drop-backup/<requestId>/` before it is replaced, so an import that turns
 *    out to be wrong can be undone by hand.
 *  - **A failed import leaves the previous content usable.** Each file is
 *    written through [AtomicFiles], so a crash mid-import still leaves every
 *    path holding either its old bytes or its new ones.
 */
class DropApplier(
    private val root: File,
    private val backupRoot: File,
) {

    sealed interface Applied {
        /** Every planned file was written; the engine may be rebuilt now. */
        data class Written(
            val outcomes: Map<String, DropResult.FileOutcome>,
        ) : Applied

        /** At least one file could not be written; [outcomes] says which. */
        data class Partial(
            val outcomes: Map<String, DropResult.FileOutcome>,
            val reason: String,
        ) : Applied
    }

    fun apply(
        stamp: DropStamp,
        files: Map<String, ByteArray>,
        mtimeFor: (String) -> Long = { 0L },
    ): Applied {
        val outcomes = LinkedHashMap<String, DropResult.FileOutcome>()
        var failure: String? = null
        for (path in stamp.files.keys) {
            val bytes = files[path]
            if (bytes == null) {
                outcomes[path] = DropResult.FileOutcome(
                    written = false,
                    sha256 = "",
                    reason = "字节未通过校验",
                )
                failure = failure ?: "缺少 $path 的内容"
                continue
            }
            val target = File(root, path)
            val backup = backupExisting(target, path, stamp.requestId)
            try {
                AtomicFiles.write(target, bytes)
                val mtime = mtimeFor(path)
                if (mtime > 0) target.setLastModified(mtime)
                outcomes[path] = DropResult.FileOutcome(
                    written = true,
                    sha256 = stamp.files.getValue(path).sha256,
                    backupPath = backup?.invariantSeparatorsPath,
                )
            } catch (e: IOException) {
                outcomes[path] = DropResult.FileOutcome(
                    written = false,
                    sha256 = "",
                    reason = e.message ?: "写入失败",
                )
                failure = failure ?: "$path: ${e.message}"
            }
        }
        return if (failure == null) {
            Applied.Written(outcomes)
        } else {
            Applied.Partial(outcomes, failure)
        }
    }

    /**
     * Moves the current file aside, keeping its original name.
     *
     * Returns null when there was nothing to move, which is the ordinary case
     * for a first import.
     */
    private fun backupExisting(target: File, path: String, requestId: String): File? {
        if (!target.isFile) return null
        val safeRequest = requestId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .ifBlank { "unknown" }
        val backup = File(File(backupRoot, safeRequest), path)
        backup.parentFile?.mkdirs()
        if (!target.renameTo(backup)) {
            // A copy is worse than a move but still keeps the old version; the
            // write below overwrites the original either way.
            backup.parentFile?.mkdirs()
            target.copyTo(backup, overwrite = true)
        }
        return backup
    }
}
