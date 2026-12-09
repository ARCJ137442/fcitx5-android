/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.state

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.lib.sync.model.SyncState
import java.io.File

/**
 * Loads and stores `state.json`.
 *
 * Corruption and schema mismatch are reported as [StateLoadResult.Corrupt]
 * instead of throwing, because the caller needs to show the user what
 * happened and keep the damaged file for inspection.
 */
class StateStore(
    private val file: File,
    private val json: Json = DefaultJson,
) {

    sealed interface StateLoadResult {
        data class Loaded(val state: SyncState) : StateLoadResult
        data object Missing : StateLoadResult
        data class Corrupt(val reason: String, val cause: Throwable? = null) : StateLoadResult
    }

    fun load(): StateLoadResult {
        if (!file.exists()) return StateLoadResult.Missing
        return try {
            val state = json.decodeFromString<SyncState>(file.readText(Charsets.UTF_8))
            if (state.schema != SyncState.SCHEMA_VERSION) {
                StateLoadResult.Corrupt("unsupported schema ${state.schema}")
            } else {
                StateLoadResult.Loaded(state)
            }
        } catch (e: SerializationException) {
            StateLoadResult.Corrupt("invalid state json", e)
        } catch (e: IllegalArgumentException) {
            StateLoadResult.Corrupt("invalid state content", e)
        } catch (e: java.io.IOException) {
            StateLoadResult.Corrupt("cannot read state file", e)
        }
    }

    fun save(state: SyncState, allowNonAtomicFallback: Boolean = false) {
        require(state.schema == SyncState.SCHEMA_VERSION) {
            "refusing to write schema ${state.schema}"
        }
        val text = json.encodeToString(SyncState.serializer(), state)
        AtomicFiles.write(
            file,
            text.toByteArray(Charsets.UTF_8),
            allowNonAtomicFallback = allowNonAtomicFallback,
        )
    }

    /** Moves a corrupt state file aside so it is not overwritten by the next save. */
    fun quarantineCorrupt(): File? {
        if (!file.exists()) return null
        val target = File(
            file.parentFile,
            "${file.name}.corrupt.${System.currentTimeMillis()}"
        )
        return if (file.renameTo(target)) target else null
    }

    companion object {
        val DefaultJson = Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
    }
}
