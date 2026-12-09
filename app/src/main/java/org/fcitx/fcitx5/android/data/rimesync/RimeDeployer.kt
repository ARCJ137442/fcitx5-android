/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.fcitx.fcitx5.android.core.deployRime
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * Asks Fcitx to redeploy Rime, then waits until Rime says it finished.
 *
 * `deployRime()` returns as soon as the request is queued, so returning from it
 * proves nothing. The confirmation is `user.yaml`'s `last_build_time` moving
 * forward: Rime writes that field when a build completes, and the sync must not
 * report success before the dictionaries it just replaced are actually loaded.
 */
object RimeDeployer {

    /**
     * Upper bound on a deploy. A big dictionary tree takes a few seconds.
     *
     * Public so callers can serialise their own work against it: `deploy()`
     * calls `finalize()` and rebuilds the whole engine, so two overlapping
     * deploys destroy each other's instance halfway through.
     */
    const val CONFIRM_TIMEOUT_MS = 20_000L

    private const val POLL_INTERVAL_MS = 500L

    /**
     * One deploy at a time, process-wide.
     *
     * A deploy is not a request that can be queued: `RimeEngine::deploy()`
     * releases every session, finalises the Rime instance and starts a full
     * rebuild. A second deploy arriving while the first is still building
     * finalises an instance that was already mid-maintenance, which is a
     * documented way to get `messageValue == "failure"`.
     *
     * The caller-level mutex in `RimeDropManager` only serialises *imports*;
     * a manual "redeploy now" from the settings page and a sync both reach
     * this object directly, so the exclusion has to live here.
     */
    private val deployLock = kotlinx.coroutines.sync.Mutex()

    /** True while a deploy is being dispatched or awaited. */
    val busy: Boolean get() = deployLock.isLocked

    sealed interface Outcome {
        /** Rime rebuilt after the request; the new dictionaries are live. */
        data class Confirmed(val buildTime: Long) : Outcome

        /** The request was accepted but no rebuild was observed in time. */
        data class Unconfirmed(val lastBuildTime: Long?, val reason: String) : Outcome

        /** Fcitx itself was unreachable, so nothing was deployed. */
        data class Unavailable(val reason: String) : Outcome
    }

    suspend fun deployAndConfirm(
        userYaml: File = File(RimeSyncPaths.rimeDir, "user.yaml"),
        timeoutMs: Long = CONFIRM_TIMEOUT_MS,
    ): Outcome = withContext(Dispatchers.IO) {
        // Overlapping deploys finalise each other's instance; wait rather than
        // interleave. The timeout covers the wait, so a stuck deploy cannot
        // block a later one forever.
        if (!deployLock.tryLock()) {
            Timber.i("rime-sync: another deploy is running, waiting for it")
            val waited = withTimeoutOrNull(timeoutMs) {
                deployLock.lock()
                true
            }
            if (waited != true) {
                return@withContext Outcome.Unconfirmed(
                    lastBuildTime = null,
                    reason = "上一次重新部署尚未完成",
                )
            }
        }
        try {
            deployLocked(userYaml, timeoutMs)
        } finally {
            deployLock.unlock()
        }
    }

    private suspend fun deployLocked(
        userYaml: File,
        timeoutMs: Long,
    ): Outcome {
        val before = readLastBuildTime(userYaml)
        val requestedAt = System.currentTimeMillis()

        // The connection is held until the rebuild is confirmed, not just until
        // the request is queued. FcitxDaemon stops the engine when the last
        // client disconnects, and the rebuild is asynchronous: dropping the
        // connection right after dispatch tears the engine down mid-deploy and
        // leaves the new dictionaries unloaded. With a UI open the input method
        // itself is a client, so this only ever bites the unattended path — the
        // one a broadcast wakes up.
        // `connect` is not suspending — it may start the engine — so it is not
        // wrapped in a timeout: cancelling a non-suspending call cannot interrupt
        // it, and a timeout that cannot fire would only be misleading.
        val connection = try {
            FcitxDaemon.connect(CONNECTION_NAME)
        } catch (e: Exception) {
            Timber.w(e, "rime-sync: cannot connect to the fcitx instance")
            null
        }
        if (connection == null) {
            return Outcome.Unavailable("无法连接输入法服务，未触发重新部署")
        }

        try {
            val dispatched = try {
                withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                    connection.runOnReady { deployRime() }
                    true
                } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!dispatched) {
                Timber.w("rime-sync: deploy request was not sent")
                return Outcome.Unavailable("无法连接输入法服务，未触发重新部署")
            }

            // The field has second-level resolution. Require both that the value
            // is not before this request and that it advances beyond a readable
            // baseline; an unchanged timestamp is not evidence of this deploy.
            val requestedSecond = requestedAt / 1000
            val confirmed = withTimeoutOrNull(timeoutMs) {
                var buildTime: Long? = null
                while (buildTime == null) {
                    val now = readLastBuildTime(userYaml)
                    if (now != null &&
                        now >= requestedSecond &&
                        (before == null || now > before)
                    ) {
                        buildTime = now
                    } else {
                        kotlinx.coroutines.delay(POLL_INTERVAL_MS)
                    }
                }
                buildTime
            }
            if (confirmed != null) {
                return Outcome.Confirmed(confirmed)
            }
            return Outcome.Unconfirmed(
                lastBuildTime = readLastBuildTime(userYaml),
                reason = "已请求重新部署，但在 ${timeoutMs / 1000} 秒内没有观察到构建完成",
            )
        } finally {
            FcitxDaemon.disconnect(CONNECTION_NAME)
        }
    }

    /**
     * Reads `var.last_build_time` without a YAML parser.
     *
     * The file is generated by Rime and the field is a fixed, top-level integer;
     * pulling in a YAML dependency to read one number would be a worse trade
     * than this small, deliberately narrow reader.
     */
    fun readLastBuildTime(userYaml: File): Long? {
        if (!userYaml.isFile) return null
        return runCatching {
            var inVar = false
            userYaml.useLines { lines ->
                for (line in lines) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                    if (!line.first().isWhitespace()) {
                        inVar = trimmed.startsWith("var:")
                        continue
                    }
                    if (!inVar) continue
                    if (!trimmed.startsWith("last_build_time:")) continue
                    val value = trimmed.removePrefix("last_build_time:").trim()
                    return@useLines value.toLongOrNull()
                }
                null
            }
        }.getOrNull()
    }

    private const val CONNECTION_NAME = "RimeLanSync"
    private const val HANDSHAKE_TIMEOUT_MS = 15_000L
}
