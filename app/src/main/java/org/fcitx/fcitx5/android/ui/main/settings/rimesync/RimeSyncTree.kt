/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.ui.main.settings.rimesync

import org.fcitx.fcitx5.android.lib.sync.plan.FileResolution
import org.fcitx.fcitx5.android.lib.sync.plan.FileState

/** One visible line of the flattened file tree. */
sealed interface TreeLine {

    val path: String

    val depth: Int

    data class Folder(
        override val path: String,
        val name: String,
        override val depth: Int,
        val expanded: Boolean,
        /** Aggregate of the files below; null while nothing has been read. */
        val state: FileState?,
        val fileCount: Int,
    ) : TreeLine

    data class File(
        override val path: String,
        val name: String,
        override val depth: Int,
        /** Null when no plan exists yet, which is the state before a preview. */
        val resolution: FileResolution?,
    ) : TreeLine
}

/**
 * Builds the flattened folder/file list.
 *
 * The tree is derived from the plan plus the local scan rather than from the
 * directory on disk: a file that only exists on the peer must appear too, or
 * the screen would hide half of what a sync would do.
 *
 * A node with children is a folder and a leaf is a file, which is decided from
 * the paths rather than from the manifests so a name that is a file on one
 * device and a folder on the other stays visible on both sides.
 */
object RimeSyncTree {

    fun flatten(
        resolutions: List<FileResolution>,
        localPaths: Collection<String>,
        expanded: Set<String>,
    ): List<TreeLine> {
        val byPath = resolutions.associateBy { it.path }
        val paths = LinkedHashSet<String>()
        paths.addAll(localPaths)
        paths.addAll(resolutions.map { it.path })
        val root = Node("", "")
        for (path in paths) {
            if (path.isBlank()) continue
            val parts = path.split('/').filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            var parent = root
            for (part in parts) {
                parent = parent.children.getOrPut(part) { Node(part, parent.path) }
            }
        }
        return buildList { walk(root, 0, byPath, expanded, this) }
    }

    private fun walk(
        folder: Node,
        depth: Int,
        byPath: Map<String, FileResolution>,
        expanded: Set<String>,
        out: MutableList<TreeLine>,
    ) {
        val folders = folder.children.values.filter { it.children.isNotEmpty() }
            .sortedBy { it.name.lowercase() }
        val files = folder.children.values.filter { it.children.isEmpty() }
            .sortedBy { it.name.lowercase() }
        for (child in folders) {
            val states = descendantStates(child, byPath)
            val open = child.path in expanded
            out += TreeLine.Folder(
                path = child.path,
                name = child.name,
                depth = depth,
                expanded = open,
                state = aggregate(states),
                fileCount = states.size,
            )
            if (open) walk(child, depth + 1, byPath, expanded, out)
        }
        for (child in files) {
            out += TreeLine.File(
                path = child.path,
                name = child.name,
                depth = depth,
                resolution = byPath[child.path],
            )
        }
    }

    private fun descendantStates(node: Node, byPath: Map<String, FileResolution>): List<FileState?> {
        val out = ArrayList<FileState?>()
        for (child in node.children.values) {
            if (child.children.isEmpty()) {
                out += byPath[child.path]?.state
            } else {
                out += descendantStates(child, byPath)
            }
        }
        return out
    }

    /**
     * The most urgent state wins, so a folder with one conflict is not shown as
     * synced. A fully deleted folder stays deleted instead of turning synced,
     * which would read as "there is something here".
     */
    private fun aggregate(states: List<FileState?>): FileState? {
        val present = states.filterNotNull()
        if (present.isEmpty()) return null
        return present.maxBy { urgency(it) }
    }

    private fun urgency(state: FileState): Int = when (state) {
        FileState.CONFLICT -> 6
        FileState.DELETE_CONFLICT -> 5
        FileState.DELETE_PENDING -> 4
        FileState.MISSING -> 3
        FileState.PENDING -> 2
        FileState.SYNCED -> 1
        FileState.DELETED -> 0
    }

    private class Node(val name: String, parentPath: String) {
        val path: String = if (parentPath.isEmpty()) name else "$parentPath/$name"
        val children = LinkedHashMap<String, Node>()
    }
}
