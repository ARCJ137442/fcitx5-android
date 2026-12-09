/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import timber.log.Timber

/**
 * Lets an ordinary app — Termux — say "a delivery is waiting".
 *
 * ## Why this is not permission-protected
 *
 * A delivery is applied at most once per `requestId`, and every file must match
 * the sha256 in the stamp before anything is written. So the worst thing an
 * unfriendly app can do here is trigger an import of a delivery that is already
 * sitting in the user-granted directory — it cannot write files, cannot choose
 * a path, and cannot cause a rebuild of anything but the stamp's own bytes.
 * Requiring a signature permission would therefore buy nothing and would rule
 * out the one caller this exists for: Termux, which holds no such permission.
 *
 * The import runs on a directory the *user* granted through the system picker;
 * this receiver only says "look now".
 *
 * ## What this cannot do
 *
 * Android 8+ does not deliver *implicit* broadcasts to manifest receivers, so
 * the sender must name the package:
 *
 * ```sh
 * am broadcast -p org.fcitx.fcitx5.android \
 *   -a org.fcitx.fcitx5.android.action.RIME_DROP_READY
 * ```
 *
 * Termux's `am` is a wrapper around the real one and cannot always be relied
 * on; when it fails, the delivery is still picked up the next time the app
 * starts, so the failure mode is "later", not "lost".
 */
class RimeDropReadyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        Timber.i("Received '${intent.action}', checking for a delivery ...")
        // Answers "nothing new" only to this request, never republishes an old
        // outcome over a newer one.
        RimeDropManager.importIfNew(quiet = false)
    }

    companion object {
        const val ACTION = "org.fcitx.fcitx5.android.action.RIME_DROP_READY"
    }
}
