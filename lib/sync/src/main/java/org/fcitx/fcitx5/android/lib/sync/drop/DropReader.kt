/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.drop

import org.fcitx.fcitx5.android.lib.sync.scan.ExcludeRules
import org.fcitx.fcitx5.android.lib.sync.scan.Hashing
import org.fcitx.fcitx5.android.lib.sync.scan.PathGuard
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Where a delivery is read from.
 *
 * An interface rather than a `File` because the app cannot open shared storage
 * with plain paths on a modern target SDK: the only access it has is a SAF tree
 * the user granted once. The verification below is the same either way.
 */
interface DropSource {

    /** The stamp text, or null when nothing was delivered. */
    fun stampText(): String?

    /** Opens [path] for reading, or null when it does not exist. */
    fun open(path: String): InputStream?

    /** A plain directory, used by tests and by any caller that has a path. */
    class OnDisk(private val dir: File) : DropSource {
        override fun stampText(): String? {
            val file = File(dir, DropStampCodec.FILE_NAME)
            if (!file.isFile) return null
            return runCatching { file.readText() }.getOrNull()
        }

        override fun open(path: String): InputStream? {
            val file = File(dir, path)
            if (!file.isFile) return null
            return runCatching { file.inputStream() }.getOrNull()
        }
    }
}

/**
 * Reads a delivery and reports what, if anything, should be imported.
 *
 * Deliberately split from the writing side: this answers "is this delivery
 * complete and safe" without touching the Rime directory, so a half-written
 * delivery or a hand-edited stamp cannot reach the engine.
 */
object DropReader {

    /** Largest single file accepted; both dictionaries are far below this. */
    const val MAX_FILE_BYTES = 64L * 1024 * 1024

    /** Deliberate ceiling: a misbehaving writer must not fill the disk. */
    const val MAX_FILES = 64

    sealed interface Reading {
        /** No stamp, so nothing was delivered. */
        data object Absent : Reading

        /** The stamp exists but cannot be trusted; [reason] is for the result file. */
        data class Invalid(val reason: String) : Reading

        /**
         * [files] carry verified bytes read into memory: the caller no longer
         * needs the drop directory to stay readable, and a file that changes
         * between verification and use cannot slip through.
         */
        data class Ready(
            val stamp: DropStamp,
            val files: Map<String, ByteArray>,
        ) : Reading
    }

    fun read(
        source: DropSource,
        excludes: ExcludeRules = ExcludeRules.Default,
    ): Reading {
        val stampText = source.stampText() ?: return Reading.Absent

        // A writer that died mid-write leaves .tmp/.part files behind. They are
        // only a problem when the stamp already points at them; the stamp is
        // written last precisely so that combination is detectable.
        val stamp = DropStampCodec.decode(stampText)
            ?: return Reading.Invalid("stamp.json 无法解析")
        if (stamp.requestId.isBlank()) return Reading.Invalid("stamp 缺少 requestId")
        if (stamp.files.isEmpty()) return Reading.Invalid("stamp 没有列出任何文件")
        if (stamp.files.size > MAX_FILES) {
            return Reading.Invalid("stamp 列出的文件过多（${stamp.files.size}）")
        }

        val verified = LinkedHashMap<String, ByteArray>()
        for ((path, meta) in stamp.files) {
            val normalized = runCatching { PathGuard.normalize(path) }.getOrNull()
                ?: return Reading.Invalid("路径不合法: $path")
            if (normalized != path) return Reading.Invalid("路径未规范化: $path")
            if (excludes.excludesPath(path)) {
                return Reading.Invalid("排除项不得投递: $path")
            }
            if (meta.size < 0 || meta.size > MAX_FILE_BYTES) {
                return Reading.Invalid("文件大小超出上限: $path")
            }
            val bytes = try {
                readBounded(source, path, meta.size)
            } catch (e: IOException) {
                return Reading.Invalid("无法读取 $path: ${e.message}")
            } ?: return Reading.Invalid("缺少文件或无法读取: $path")
            // The length is checked on the bytes actually read, not on a
            // provider-reported size: SAF providers are allowed to report
            // statSize = -1, and trusting that would reject good files.
            if (bytes.size.toLong() != meta.size) {
                return Reading.Invalid("长度与 stamp 不符: $path")
            }
            if (Hashing.sha256(bytes) != meta.sha256) {
                return Reading.Invalid("sha256 与 stamp 不符: $path")
            }
            verified[path] = bytes
        }
        return Reading.Ready(stamp, verified)
    }

    /**
     * Reads at most [expected] bytes, plus one to detect growth.
     *
     * Works on the stream rather than a directory entry, so it does not depend
     * on a provider reporting a size. A file that grew past the stamp is
     * rejected instead of truncated into something that would pass the hash.
     */
    private fun readBounded(source: DropSource, path: String, expected: Long): ByteArray? {
        val input = source.open(path) ?: return null
        input.use { stream ->
            val out = java.io.ByteArrayOutputStream(minOf(expected, 64 * 1024).toInt())
            val buffer = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                if (total > expected) return null
                out.write(buffer, 0, count)
            }
            return out.toByteArray()
        }
    }
}
