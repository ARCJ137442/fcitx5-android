/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.scan

import java.io.File

class InvalidPathException(message: String) : IllegalArgumentException(message)

/**
 * Validates paths that arrive from the network or from a peer manifest.
 *
 * The rule is deliberately strict: nothing that could escape [root] or mean
 * something different on two devices is allowed through.
 */
object PathGuard {

    const val MAX_PATH_LENGTH = 1024
    const val MAX_SEGMENT_LENGTH = 255

    /**
     * Normalizes a relative path to `/` separators and rejects anything that
     * is not a plain, relative, segment-by-segment path.
     */
    fun normalize(raw: String): String {
        if (raw.isEmpty()) throw InvalidPathException("empty path")
        if (raw.length > MAX_PATH_LENGTH) {
            throw InvalidPathException("path too long: ${raw.length}")
        }
        if (raw.startsWith('/') || raw.startsWith('\\')) {
            throw InvalidPathException("absolute path: $raw")
        }
        if (raw.any { it == '\\' }) {
            throw InvalidPathException("backslash in path: $raw")
        }
        for (ch in raw) {
            if (ch.code < 0x20 || ch.code == 0x7f) {
                throw InvalidPathException("control character in path: $raw")
            }
        }
        val segments = raw.split('/')
        for (segment in segments) {
            if (segment.isEmpty()) throw InvalidPathException("empty segment: $raw")
            if (segment == "." || segment == "..") {
                throw InvalidPathException("relative segment in path: $raw")
            }
            if (segment.length > MAX_SEGMENT_LENGTH) {
                throw InvalidPathException("segment too long: $raw")
            }
        }
        return segments.joinToString("/")
    }

    /**
     * True when [target] (after resolving symlinks) is [root] itself or lies
     * below it. Callers must use this before reading or writing a path that
     * came from a peer.
     */
    fun contains(root: File, target: File): Boolean {
        val rootPath = root.canonicalFile.path
        val targetPath = target.canonicalFile.path
        return targetPath == rootPath ||
                targetPath.startsWith(rootPath + File.separator)
    }

    /** Resolves a relative path below [root], rejecting escapes. */
    fun resolve(root: File, relative: String): File {
        val normalized = normalize(relative)
        val target = File(root, normalized)
        if (!contains(root, target)) {
            throw InvalidPathException("path escapes sync root: $relative")
        }
        return target
    }
}
