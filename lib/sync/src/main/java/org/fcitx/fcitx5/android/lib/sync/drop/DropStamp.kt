/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.drop

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The handshake files a writer leaves in the drop directory.
 *
 * The writer is whatever can reach the directory — Termux on the same tablet,
 * a desktop over a share — and the reader is the app. [stamp] is written last
 * and names the exact bytes; anything that does not match it is ignored rather
 * than half-imported.
 */
@Serializable
data class DropStamp(
    /** Changes for every delivery; the reader must not apply one twice. */
    val requestId: String,
    /** Root-relative paths, the same names used inside the Rime user dir. */
    val files: Map<String, DropFile>,
    val writtenAt: Long = 0,
) {
    @Serializable
    data class DropFile(
        val sha256: String,
        val size: Long,
    )
}

/** What the app did with a delivery, for the writer to read back. */
@Serializable
data class DropResult(
    val requestId: String,
    val status: Status,
    /** Per-path outcome, including the hash that was actually written. */
    val files: Map<String, FileOutcome> = emptyMap(),
    val deploy: DeployOutcome? = null,
    val message: String? = null,
    val finishedAt: Long = System.currentTimeMillis(),
) {
    @Serializable
    enum class Status {
        /** Files replaced and the engine rebuilt. */
        APPLIED,

        /** Files were fine but Rime did not confirm a rebuild in time. */
        DEPLOY_UNCONFIRMED,

        /** Nothing was touched; [message] says why. */
        REJECTED,
    }

    @Serializable
    data class FileOutcome(
        val written: Boolean,
        val sha256: String,
        val backupPath: String? = null,
        val reason: String? = null,
    )

    @Serializable
    data class DeployOutcome(
        val confirmed: Boolean,
        val lastBuildTime: Long? = null,
        val reason: String? = null,
    )

    fun encode(): String = Format.encodeToString(serializer(), this)

    companion object {
        private val Format = Json { prettyPrint = true; encodeDefaults = true }

        fun decode(text: String): DropResult? =
            runCatching { Format.decodeFromString(serializer(), text) }.getOrNull()
    }
}

object DropStampCodec {

    const val FILE_NAME = "stamp.json"
    const val RESULT_FILE_NAME = "result.json"

    /** Suffixes a writer must not leave in the directory once it is done. */
    val TRANSIENT_SUFFIXES = listOf(".tmp", ".part")

    private val Format = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(stamp: DropStamp): String = Format.encodeToString(DropStamp.serializer(), stamp)

    fun decode(text: String): DropStamp? =
        runCatching { Format.decodeFromString(DropStamp.serializer(), text) }.getOrNull()
}
