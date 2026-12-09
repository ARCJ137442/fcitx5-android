/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import org.fcitx.fcitx5.android.utils.appContext
import java.io.File
import java.io.IOException

/**
 * Where the sync reads from and writes to.
 *
 * The root is the Rime user directory the engine already deploys into, and the
 * metadata is its sibling `rime-lan-sync/` — inside `data/` so it is not part
 * of the Rime tree that gets scanned, and outside `rime/` so a Rime reset
 * cannot take the group key with it.
 */
object RimeSyncPaths {

    /** `<external files>/data/rime`, the directory `Fcitx` hands to the engine. */
    val rimeDir: File
        get() {
            val external = appContext.getExternalFilesDir(null)
                ?: throw IOException("外部存储不可用，无法定位 Rime 目录")
            return File(File(external, "data"), "rime")
        }

    /** `<external files>/data/rime-lan-sync`. */
    val metaDir: File
        get() = File(rimeDir.parentFile, "rime-lan-sync")

    val keyFile: File get() = File(metaDir, "group.key")

    /** A per-installation identifier for the sync group, human-copyable. */
    fun newGroupId(random: java.security.SecureRandom = java.security.SecureRandom()): String {
        val alphabet = "ACDEFGHJKLMNPQRTUVWXY34679"
        val body = (0 until 8).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        return "RIME-${body.substring(0, 4)}-${body.substring(4)}"
    }
}
