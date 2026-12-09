/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import android.content.Context
import android.os.Build
import org.fcitx.fcitx5.android.utils.appContext
import java.security.SecureRandom

/**
 * The bits of the sync that live in SharedPreferences rather than `state.json`.
 *
 * Only what belongs to *this installation*: the device id has to exist before
 * any group does, and the display name is a UI preference. Group membership,
 * baselines and tombstones all live in `state.json`, because they are written
 * by the engine and must move together.
 */
object RimeSyncPrefs {

    private const val FILE = "rime_lan_sync"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_AUTO_DEPLOY = "auto_deploy"

    private val prefs by lazy {
        appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    /** Stable per installation; never derived from the group. */
    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, null) ?: newDeviceId().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, null) ?: defaultDeviceName()
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    /** Deploy Rime as soon as a sync round writes something. */
    var autoDeploy: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DEPLOY, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DEPLOY, value).apply()

    private fun newDeviceId(): String {
        val random = SecureRandom()
        return buildString {
            append("dev-")
            repeat(8) { append("0123456789abcdef"[random.nextInt(16)]) }
        }
    }

    /** `Build.MODEL` is what the user calls the device, until they rename it. */
    private fun defaultDeviceName(): String =
        Build.MODEL?.trim()?.takeIf { it.isNotEmpty() } ?: "Android"
}
