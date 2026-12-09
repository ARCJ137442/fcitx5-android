/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.scan

/**
 * Fixed denylist for the Rime user directory.
 *
 * `build/` and `*.userdb/` are librime's compiled output and LevelDB state;
 * copying them between devices corrupts them. `user.yaml` and
 * `installation.yaml` describe one specific installation. `sync/` is Rime's
 * own userdb snapshot area. `.git/` is not Rime data and would be huge.
 */
class ExcludeRules(
    private val directoryNames: Set<String> = DEFAULT_DIRECTORY_NAMES,
    private val directorySuffixes: Set<String> = DEFAULT_DIRECTORY_SUFFIXES,
    private val fileNames: Set<String> = DEFAULT_FILE_NAMES,
    private val fileSuffixes: Set<String> = DEFAULT_FILE_SUFFIXES,
) {

    fun isExcludedDirectory(name: String): Boolean =
        name in directoryNames || directorySuffixes.any { name.endsWith(it) }

    fun isExcludedFile(name: String): Boolean =
        name in fileNames || fileSuffixes.any { name.endsWith(it) }

    fun isExcluded(relativePath: String, directory: Boolean): Boolean {
        val name = relativePath.substringAfterLast('/')
        return if (directory) isExcludedDirectory(name) else isExcludedFile(name)
    }

    /**
     * True when a root-relative path must never take part in sync, judged
     * segment by segment: an excluded ancestor excludes everything under it.
     *
     * This is the check for paths that arrive from somewhere other than our
     * own scan (a peer manifest), where the file/directory distinction the
     * scanner has is not available.
     */
    fun excludesPath(relativePath: String): Boolean {
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return true
        for (index in segments.indices) {
            val name = segments[index]
            if (index == segments.lastIndex) {
                return isExcludedDirectory(name) || isExcludedFile(name)
            }
            if (isExcludedDirectory(name)) return true
        }
        return false
    }

    fun reason(relativePath: String, directory: Boolean): String {
        val name = relativePath.substringAfterLast('/')
        return when {
            directory && name == "build" -> "librime 编译产物"
            directory && name.endsWith(".userdb") -> "LevelDB 运行态"
            directory && name == "sync" -> "Rime 自带同步目录"
            directory && name == ".git" -> "Git 元数据"
            !directory && (name == "user.yaml" || name == "installation.yaml") ->
                "本机安装信息"
            !directory && name.endsWith(".rimelansync.tmp") -> "同步临时文件"
            !directory && name.endsWith(".rimelansync.part") -> "同步临时文件"
            else -> "固定排除项"
        }
    }

    companion object {
        val DEFAULT_DIRECTORY_NAMES = setOf("build", "sync", ".git")
        val DEFAULT_DIRECTORY_SUFFIXES = setOf(".userdb")

        val DEFAULT_FILE_NAMES = setOf(
            "user.yaml",
            "installation.yaml",
            "rime.lock",
            "rime.log",
            ".DS_Store",
            "Thumbs.db",
        )
        val DEFAULT_FILE_SUFFIXES = setOf(
            ".userdb",
            ".userdb.txt",
            ".rimelansync.tmp",
            ".rimelansync.part",
        )

        // Must stay last: constructing this reads the constants above, and
        // companion properties initialize in declaration order.
        val Default = ExcludeRules()
    }
}
