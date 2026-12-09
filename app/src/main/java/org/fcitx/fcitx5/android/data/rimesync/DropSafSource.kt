/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import org.fcitx.fcitx5.android.lib.sync.drop.DropSource
import org.fcitx.fcitx5.android.lib.sync.drop.DropStampCodec
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.FileInputStream
import java.io.InputStream

/**
 * The drop directory, reached through a SAF tree the user granted once.
 *
 * A plain path would be simpler, but the app holds no storage permission and
 * must not ask for one: the whole point of SAF here is that the grant covers
 * exactly one directory and survives reboots without Shizuku.
 */
class DropSafSource(
    private val ctx: Context,
    private val treeUri: Uri,
) : DropSource {

    companion object {
        /**
         * Human-readable log of what the app did, kept in the drop directory.
         *
         * Nothing else leaves a trace: an import shows no notification and
         * opens no screen, and the Rime directory is not readable by a file
         * manager. Without this file there is no way to tell "it ran and found
         * nothing" from "it never ran".
         */
        const val STATUS_FILE_NAME = "status.txt"
        private const val MAX_STATUS_LINES = 200
    }

    private fun documentUri(path: String): Uri? {
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return null
        val docId = "$treeDocId/$path"
        return runCatching { DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) }
            .getOrNull()
    }

    override fun stampText(): String? {
        val uri = documentUri(DropStampCodec.FILE_NAME) ?: return null
        return runCatching {
            ctx.contentResolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            }
        }.onFailure { Timber.w(it, "rime-drop: cannot read stamp") }.getOrNull()
    }

    override fun open(path: String): InputStream? {
        val uri = documentUri(path) ?: return null
        return runCatching { ctx.contentResolver.openInputStream(uri) }.getOrNull()
    }

    /** Reads a small text file from the tree, or null when it is not there. */
    fun readText(name: String): String? {
        val uri = documentUri(name) ?: return null
        return runCatching {
            ctx.contentResolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            }
        }.getOrNull()
    }

    /**
     * Creates or replaces [name] with [text].
     *
     * [documentUri] builds a URI for any path whether or not it exists, so the
     * first write to a name cannot rely on it: opening a document that is not
     * there fails with `FileNotFoundException`, and `openOutputStream` inside
     * SAF cannot create one. So the flow is: try to write; on failure create
     * the document and write again.
     */
    fun writeText(name: String, text: String, mime: String = "application/json") {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val existing = documentUri(name)
        val written = existing != null && runCatching {
            ctx.contentResolver.openOutputStream(existing, "wt")
        }.getOrNull()?.use { it.write(bytes); it.flush() } != null
        if (written) return

        val created = createDocument(name, mime) ?: throw java.io.IOException("无法创建 $name")
        val stream = ctx.contentResolver.openOutputStream(created, "wt")
            ?: throw java.io.IOException("无法写入 $name")
        stream.use {
            it.write(bytes)
            it.flush()
        }
    }

    /**
     * Adds one line to the human-readable status file.
     *
     * This is the only evidence a user has that the app did anything: the
     * import leaves no notification and no visible screen, and the Rime
     * directory itself is outside what a file manager can open. The file is
     * small and capped, so rewriting it instead of appending is safe and works
     * on providers that do not support append.
     */
    fun appendStatus(line: String) {
        val previous = readText(STATUS_FILE_NAME).orEmpty()
            .lines()
            .filter { it.isNotBlank() }
            .takeLast(MAX_STATUS_LINES - 1)
        writeText(STATUS_FILE_NAME, (previous + line).joinToString("\n") + "\n", "text/plain")
    }

    /**
     * Writes `result.json` into the same tree.
     *
     * Failure is not fatal: the result is also kept in the app's own state, so
     * a read-only tree only loses the writer's feedback, not the import.
     */
    fun writeResult(text: String) {
        writeText(DropStampCodec.RESULT_FILE_NAME, text)
    }

    /**
     * Mime type is explicit rather than guessed: a provider is allowed to
     * refuse to create a document whose type does not match its extension.
     */
    private fun createDocument(name: String, mime: String): Uri? {
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return null
        val parent = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        }.getOrNull() ?: return null
        return runCatching {
            DocumentsContract.createDocument(ctx.contentResolver, parent, mime, name)
        }.onFailure { Timber.w(it, "rime-drop: cannot create $name") }.getOrNull()
    }
}

/**
 * Remembers which SAF tree is the drop directory.
 *
 * Persisted as a URI string plus the grant flag: `takePersistableUriPermission`
 * is what makes the grant outlive the process, and storing it without the flag
 * would look configured while failing on the next launch.
 */
object DropPrefs {

    private const val FILE = "rime_drop"
    private const val KEY_TREE = "tree_uri"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_APPLIED = "last_applied_request"
    private const val KEY_LAST_RESULT = "last_result"
    private const val KEY_WATERMARK = "applied_watermark"

    private val prefs: SharedPreferences
        get() = appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var treeUri: Uri?
        get() = prefs.getString(KEY_TREE, null)?.let { runCatching { Uri.parse(it) }.getOrNull() }
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_TREE) else putString(KEY_TREE, value.toString())
            }.apply()
        }

    /** Off by default: importing on every launch is not something to opt out of. */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    var lastAppliedRequest: String?
        get() = prefs.getString(KEY_LAST_APPLIED, null)
        set(value) = prefs.edit().putString(KEY_LAST_APPLIED, value).apply()

    var lastResult: String?
        get() = prefs.getString(KEY_LAST_RESULT, null)
        set(value) = prefs.edit().putString(KEY_LAST_RESULT, value).apply()

    /**
     * The `writtenAt` of the newest delivery this install has applied.
     *
     * A separate key from [lastAppliedRequest] on purpose: that one names a
     * single request and is lost when the app is reinstalled, while this one
     * answers "how new must a delivery be to count as new". It survives an
     * update (it lives in the app's own prefs, not in the Rime directory) but
     * not a reinstall, which is why a delivery is only skipped when the writer
     * provided a timestamp at all.
     */
    var appliedWatermark: Long
        get() = prefs.getLong(KEY_WATERMARK, 0L)
        set(value) = prefs.edit().putLong(KEY_WATERMARK, value).apply()

    fun clear() {
        treeUri = null
        lastAppliedRequest = null
        lastResult = null
        appliedWatermark = 0
    }

    /** Opens the tree the stored URI points at, or null when nothing is usable. */
    fun source(): DropSource? {
        val uri = treeUri ?: return null
        return DropSafSource(appContext, uri)
    }
}
