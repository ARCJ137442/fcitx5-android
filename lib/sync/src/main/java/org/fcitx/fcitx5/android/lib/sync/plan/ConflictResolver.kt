/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.plan

/**
 * Picks the default version in a conflict.
 *
 * Newest mtime wins by default. When the two newest versions are within
 * [TIE_WINDOW_MS] the clocks are not trustworthy enough (and the edit may be
 * genuinely simultaneous), so there is no default and the UI must ask.
 */
object ConflictResolver {

    const val TIE_WINDOW_MS = 2_000L

    /** Orders distinct versions newest first, with a stable tie-break by hash. */
    fun candidates(versions: List<VersionCandidate>): List<VersionCandidate> =
        versions.sortedWith(compareByDescending<VersionCandidate> { it.mtime }.thenBy { it.sha256 })

    /**
     * @return the version to apply by default, or null when the user must
     *   choose (tie within [tieWindowMs]).
     */
    fun defaultWinner(
        candidates: List<VersionCandidate>,
        tieWindowMs: Long = TIE_WINDOW_MS,
    ): VersionCandidate? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        val newest = candidates[0]
        val second = candidates[1]
        return if (newest.mtime - second.mtime > tieWindowMs) newest else null
    }

    fun needsUserChoice(
        candidates: List<VersionCandidate>,
        tieWindowMs: Long = TIE_WINDOW_MS,
    ): Boolean = candidates.size > 1 && defaultWinner(candidates, tieWindowMs) == null
}
