/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.drop

import org.fcitx.fcitx5.android.lib.sync.scan.Hashing
import java.io.File

/**
 * Decides whether a delivery would change anything.
 *
 * This lives in `:lib:sync` rather than beside the app code so the rule can be
 * tested. It guards a specific failure: a stamp can sit in the drop directory
 * for hours, and applying it later replaces whatever is on disk now. When the
 * bytes are identical there is nothing to apply, and — more importantly —
 * nothing that could be reverted.
 *
 * The check is intentionally independent of the caller's intent. A forced
 * import means "do not skip this because it was applied before"; it does not
 * mean "rewrite identical bytes and rebuild the engine for nothing".
 */
object DropNoOp {

    /**
     * True when every file the stamp lists already holds exactly those bytes.
     *
     * A missing file, a different length, or a different hash all mean a real
     * change. An empty stamp is never a no-op: it says nothing about the disk.
     */
    fun matches(root: File, stamp: DropStamp): Boolean {
        if (stamp.files.isEmpty()) return false
        for ((path, meta) in stamp.files) {
            val file = File(root, path)
            if (!file.isFile) return false
            if (file.length() != meta.size) return false
            val actual = runCatching { Hashing.sha256(file.readBytes()) }.getOrNull()
                ?: return false
            if (actual != meta.sha256) return false
        }
        return true
    }
}
