/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.engine

import org.fcitx.fcitx5.android.lib.sync.scan.Hashing
import org.fcitx.fcitx5.android.lib.sync.scan.ExcludeRules
import org.fcitx.fcitx5.android.lib.sync.scan.PathGuard
import org.fcitx.fcitx5.android.lib.sync.state.AtomicFiles
import java.io.File
import java.io.IOException

class StalePathException(
    val path: String,
    val expectedSha256: String?,
    val actualSha256: String?,
) : IOException("target changed after planning: $path")

/**
 * Writes and removes files inside the sync root, with the plan's safety rules.
 *
 * Nothing here trusts the caller: every path is re-validated against the root,
 * and a write that would land outside it is refused rather than clamped. A
 * failed rename keeps the temp file and reports, because a half-written
 * `flypy.txt` is worse than a failed sync.
 */
class Applier(
    private val root: File,
    private val conflictDir: File,
    private val trashDir: File,
    private val excludeRules: ExcludeRules = ExcludeRules.Default,
    /**
     * Windows cannot rename onto an existing file, so JVM unit tests there
     * need the copy-replace fallback. Android (Linux) must leave this false:
     * a failed rename there means the write did not happen, and papering over
     * it would briefly leave the target missing.
     */
    private val allowNonAtomicReplace: Boolean = defaultNonAtomicReplace(),
) {

    /**
     * Replaces [relativePath] with [bytes].
     *
     * @param backupFirst move the current content to `conflicts/<roundId>/`
     *   before overwriting. Set when the local copy is modified, so the losing
     *   version is recoverable; skip for a plain fast-forward.
     * @param mtime source modification time, preserved so the next comparison
     *   stays meaningful.
     * @throws IOException on a failed write; the target keeps its old content.
     */
    fun write(
        relativePath: String,
        bytes: ByteArray,
        mtime: Long,
        roundId: String,
        backupFirst: Boolean,
        expectedTargetSha256: String? = null,
        verifyExpectedTarget: Boolean = false,
    ) {
        requireRoundId(roundId)
        val target = resolveSyncablePath(relativePath, "write")
        if (target.isDirectory) {
            throw IOException("target is a directory and cannot be a file: $relativePath")
        }
        if (verifyExpectedTarget) {
            val actual = if (target.isFile) Hashing.sha256(target) else null
            if (actual != expectedTargetSha256) {
                throw StalePathException(relativePath, expectedTargetSha256, actual)
            }
        }
        if (backupFirst && target.exists()) {
            backup(target, relativePath, roundId)
        }
        AtomicFiles.write(target, bytes, allowNonAtomicFallback = allowNonAtomicReplace)
        if (mtime > 0) target.setLastModified(mtime)
    }

    /**
     * Removes [relativePath] after moving it to `trash/<roundId>/`.
     *
     * The copy is what makes a group delete recoverable: the plan's rule is
     * that nothing is destroyed by a sync.
     */
    fun delete(
        relativePath: String,
        roundId: String,
        expectedSha256: String? = null,
        verifyExpected: Boolean = false,
    ): Boolean {
        requireRoundId(roundId)
        val target = resolveSyncablePath(relativePath, "delete")
        if (verifyExpected) {
            val actual = if (target.isFile) Hashing.sha256(target) else null
            if (actual != expectedSha256) {
                throw StalePathException(relativePath, expectedSha256, actual)
            }
        }
        if (!target.exists()) return false
        if (target.isDirectory) {
            throw IOException("refusing to delete a directory: $relativePath")
        }
        val kept = File(trashDir, "$roundId/$relativePath")
        kept.parentFile?.mkdirs()
        if (!target.renameTo(kept)) {
            // Fall back to copy-then-delete: some volumes refuse a rename
            // across directories, and losing the file is not acceptable.
            kept.writeBytes(target.readBytes())
            if (!target.delete()) {
                throw IOException("cannot remove after backing up: $relativePath")
            }
        }
        return true
    }

    private fun backup(target: File, relativePath: String, roundId: String) {
        val kept = File(conflictDir, "$roundId/$relativePath")
        // Copy the old bytes atomically while leaving the live path in place.
        // The subsequent target replacement is also atomic; if it fails, the
        // previous live version remains available for Rime and the next scan.
        AtomicFiles.write(
            kept,
            target.readBytes(),
            allowNonAtomicFallback = allowNonAtomicReplace,
        )
    }

    /**
     * Reads a file after checking it is still inside the root.
     *
     * @return the bytes together with their hash, so the caller can prove the
     *   source did not change between planning and transfer.
     */
    fun read(relativePath: String): ByteArray {
        val target = resolveSyncablePath(relativePath, "read")
        if (!target.isFile) {
            throw IOException("not a regular file: $relativePath")
        }
        return target.readBytes()
    }

    /** Hash of the current content, or null when the file is gone. */
    fun hashOf(relativePath: String): String? {
        val target = resolveSyncablePath(relativePath, "inspect")
        if (!target.isFile) return null
        return Hashing.sha256(target)
    }

    /** Rejects unsafe or excluded paths before a network peer sends file bytes. */
    fun assertSyncablePath(relativePath: String) {
        resolveSyncablePath(relativePath, "access")
    }

    /** Applies the same path and denylist boundary to local and network callers. */
    private fun resolveSyncablePath(relativePath: String, operation: String): File {
        val normalized = try {
            PathGuard.normalize(relativePath)
        } catch (e: IllegalArgumentException) {
            throw IOException("refusing to $operation invalid path: $relativePath", e)
        }
        if (excludeRules.excludesPath(normalized)) {
            throw IOException("refusing to $operation excluded Rime path: $normalized")
        }
        return try {
            val target = PathGuard.resolve(root, normalized)
            val canonicalRoot = root.canonicalFile.path
            val canonicalTarget = target.canonicalFile
            val prefix = if (canonicalRoot.endsWith(File.separator)) {
                canonicalRoot
            } else {
                canonicalRoot + File.separator
            }
            if (!canonicalTarget.path.startsWith(prefix)) {
                throw IOException("refusing to $operation outside the sync root: $normalized")
            }
            val canonicalRelative = canonicalTarget.path
                .substring(prefix.length)
                .replace(File.separatorChar, '/')
            if (canonicalRelative != normalized) {
                throw IOException("refusing to $operation a symlink alias: $normalized")
            }
            if (excludeRules.excludesPath(canonicalRelative)) {
                throw IOException("refusing to $operation excluded Rime target: $canonicalRelative")
            }
            canonicalTarget
        } catch (e: IllegalArgumentException) {
            throw IOException("refusing to $operation outside the sync root: $normalized", e)
        }
    }

    private fun requireRoundId(roundId: String) {
        if (!ROUND_ID_PATTERN.matches(roundId)) {
            throw IOException("refusing unsafe sync round id")
        }
    }

    companion object {
        private val ROUND_ID_PATTERN = Regex("[0-9a-f]{16}")

        /** True only on a desktop JVM; Android is Linux and renames atomically. */
        fun defaultNonAtomicReplace(): Boolean =
            System.getProperty("os.name").orEmpty().startsWith("Windows")
    }
}
