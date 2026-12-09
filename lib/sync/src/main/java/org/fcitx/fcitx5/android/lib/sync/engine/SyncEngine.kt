/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.engine

import org.fcitx.fcitx5.android.lib.sync.crypto.Proofs
import org.fcitx.fcitx5.android.lib.sync.model.BaselineEntry
import org.fcitx.fcitx5.android.lib.sync.model.DeviceManifest
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone
import org.fcitx.fcitx5.android.lib.sync.scan.Hashing
import org.fcitx.fcitx5.android.lib.sync.plan.DeviceFileStatus
import org.fcitx.fcitx5.android.lib.sync.plan.FileResolution
import org.fcitx.fcitx5.android.lib.sync.plan.FileState
import org.fcitx.fcitx5.android.lib.sync.plan.Planner
import org.fcitx.fcitx5.android.lib.sync.plan.SyncPlan
import org.fcitx.fcitx5.android.lib.sync.protocol.Chunk
import org.fcitx.fcitx5.android.lib.sync.protocol.ControlJson
import org.fcitx.fcitx5.android.lib.sync.protocol.DeleteRequest
import org.fcitx.fcitx5.android.lib.sync.protocol.DeleteResult
import org.fcitx.fcitx5.android.lib.sync.protocol.DoneAck
import org.fcitx.fcitx5.android.lib.sync.protocol.DoneCommitAck
import org.fcitx.fcitx5.android.lib.sync.protocol.DoneMessage
import org.fcitx.fcitx5.android.lib.sync.protocol.FileDone
import org.fcitx.fcitx5.android.lib.sync.protocol.FileAck
import org.fcitx.fcitx5.android.lib.sync.protocol.FileReady
import org.fcitx.fcitx5.android.lib.sync.protocol.FileError
import org.fcitx.fcitx5.android.lib.sync.protocol.FileMeta
import org.fcitx.fcitx5.android.lib.sync.protocol.FileRequest
import org.fcitx.fcitx5.android.lib.sync.protocol.FrameCodec
import org.fcitx.fcitx5.android.lib.sync.protocol.FrameType
import org.fcitx.fcitx5.android.lib.sync.protocol.ManifestPage
import org.fcitx.fcitx5.android.lib.sync.protocol.SecureChannel
import org.fcitx.fcitx5.android.lib.sync.protocol.SourceChanged
import org.fcitx.fcitx5.android.lib.sync.protocol.Stale
import org.fcitx.fcitx5.android.lib.sync.scan.PathGuard
import java.io.File
import java.io.IOException

/** What the user (or the default policy) wants done with one file. */
interface Decisions {

    sealed interface Choice {
        /** Converge on the given content hash. */
        data class Adopt(val sha256: String) : Choice

        /** Remove the file everywhere in the group, with a local trash copy. */
        data object DeleteEverywhere : Choice

        /** A delete explicitly confirmed against the exact previewed state. */
        data class ConfirmedDelete(val snapshot: DeleteSnapshot) : Choice

        /** Leave the file alone this round; it stays in the plan with its state. */
        data object Skip : Choice

        /** Leave an out-of-scope path untouched, including its baseline. */
        data object SkipOutsideScope : Choice

        /** A consistent path may refresh its agreed timestamp without transfer. */
        data object KeepBaseline : Choice
    }

    fun decide(resolution: FileResolution): Choice
}

data class DeleteDeviceSnapshot(
    val deviceId: String,
    val record: FileRecord?,
    val tombstone: Tombstone?,
    val baseline: BaselineEntry?,
)

data class DeleteSnapshot(
    val path: String,
    val state: FileState,
    val devices: List<DeleteDeviceSnapshot>,
    val deletedBy: List<String>,
    val lastSha256: String?,
    val survivors: List<String>,
) {
    companion object {
        fun capture(resolution: FileResolution): DeleteSnapshot = DeleteSnapshot(
            path = resolution.path,
            state = resolution.state,
            devices = resolution.devices.sortedBy { it.deviceId }.map {
                DeleteDeviceSnapshot(
                    deviceId = it.deviceId,
                    record = it.record,
                    tombstone = it.tombstone,
                    baseline = it.baseline,
                )
            },
            deletedBy = resolution.delete?.deletedBy.orEmpty().sorted(),
            lastSha256 = resolution.delete?.lastSha256,
            survivors = resolution.delete?.survivors.orEmpty().sorted(),
        )
    }
}

/**
 * The default policy: follow the planner's default winner, never delete
 * without an explicit instruction, and skip anything the planner says is not
 * safe to resolve automatically.
 */
object FollowPlan : Decisions {
    override fun decide(resolution: FileResolution): Decisions.Choice = when (resolution.state) {
        FileState.DELETE_PENDING, FileState.DELETE_CONFLICT -> Decisions.Choice.Skip
        FileState.SYNCED, FileState.DELETED -> Decisions.Choice.KeepBaseline
        else -> {
            val winner = resolution.winner
            if (winner != null && (!resolution.needsUserChoice || resolution.candidates.size == 1)) {
                Decisions.Choice.Adopt(winner.sha256)
            } else {
                Decisions.Choice.Skip
            }
        }
    }
}

/** Answers from a per-path map, falling back to [FollowPlan] for unlisted files. */
class MapDecisions(
    private val map: Map<String, Decisions.Choice>,
    private val onlyPaths: Set<String>? = null,
    private val deleteSnapshots: Map<String, DeleteSnapshot> = emptyMap(),
) : Decisions {
    override fun decide(resolution: FileResolution): Decisions.Choice {
        if (onlyPaths != null && resolution.path !in onlyPaths) {
            return Decisions.Choice.SkipOutsideScope
        }
        return when (val choice = map[resolution.path] ?: FollowPlan.decide(resolution)) {
            Decisions.Choice.DeleteEverywhere ->
                deleteSnapshots[resolution.path]?.let { Decisions.Choice.ConfirmedDelete(it) }
                    ?: Decisions.Choice.Skip
            else -> choice
        }
    }
}

data class RoundReport(
    val roundId: String,
    val applied: List<String>,
    val skipped: List<String>,
    val errors: List<String>,
    val peerDeviceId: String,
    val peerDeviceName: String,
    /**
     * True when the peer only exchanged manifests and left without writing, so
     * the server side knows not to report the missing [DoneMessage] as a fault.
     */
    val previewed: Boolean = false,
) {
    val isClean: Boolean get() = errors.isEmpty()
}

/**
 * The result of a read-only round: what both devices would do, with nothing
 * written on either side.
 *
 * The UI needs this before the user commits: the file tree shows each file's
 * state per device, and the plan behind those labels is exactly the one a
 * later round would apply.
 */
data class PreviewReport(
    val peerDeviceId: String,
    val peerDeviceName: String,
    val scanComplete: Boolean,
    val local: DeviceManifest,
    val peer: DeviceManifest,
    val plan: SyncPlan,
    /**
     * The peer's bytes for the conflicting paths, so the diff view can show
     * both versions without a second connection. Bounded by
     * [SyncEngine.PREVIEW_CONTENT_MAX_BYTES] per file and
     * [SyncEngine.PREVIEW_CONTENT_MAX_FILES] in total; a file that is too big
     * is simply absent and the UI says so instead of showing half a diff.
     */
    val peerContents: Map<String, ByteArray> = emptyMap(),
) {
    fun peerContent(path: String): ByteArray? = peerContents[path]
}

/**
 * Orchestrates one round between two devices.
 *
 * The connecting device is the coordinator: it reads both manifests, runs the
 * planner and drives every transfer. The other side is purely reactive — it
 * answers requests in the order they arrive and never initiates one — which is
 * what keeps a blocking socket from deadlocking when both ends have work.
 *
 * All file movement is one-directional at a time: the coordinator either
 * requests a file from the peer or pushes one to it, and the peer only speaks
 * in response.
 */
class SyncEngine(
    private val endpoint: Endpoint,
    private val groupKey: ByteArray,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val tmpDir: File = File(endpoint.metaDir, "tmp")

    // ---------------------------------------------------------------- client

    /**
     * Coordinator side.
     *
     * @throws IOException when the connection or the handshake fails; the
     *   state on disk is exactly as it was, because nothing is committed until
     *   the round's [DoneMessage] has been acknowledged.
     */
    fun runClient(
        channel: SecureChannel,
        groupHandle: String,
        decisions: Decisions = FollowPlan,
        onProgress: (Progress) -> Unit = {},
    ): RoundReport = endpoint.withRoundLock {
        runClientLocked(channel, groupHandle, decisions, onProgress)
    }

    private fun runClientLocked(
        channel: SecureChannel,
        groupHandle: String,
        decisions: Decisions,
        onProgress: (Progress) -> Unit,
    ): RoundReport {
        val roundId = Proofs.randomHex(bytes = 8)
        val peer = channel.clientHandshake(
            groupKey,
            endpoint.deviceId,
            endpoint.deviceName,
            groupHandle,
        )
        onProgress(Progress.Scanning)
        val scan = endpoint.scan(forceRehash = true)
        var local = endpoint.manifest()

        onProgress(Progress.Exchanging)
        sendManifest(channel, roundId, local)
        val peerManifest = readManifest(channel)?.manifest
            ?: throw IOException("对端未发送清单")
        endpoint.reconcilePendingCommit(peerManifest)
        local = endpoint.manifest()
        if (peerManifest.deviceId == endpoint.deviceId) {
            throw IOException("对端与本机设备 ID 相同，无法同步")
        }

        if (!scan.complete) {
            // A directory we could not read means our "file is gone" view is
            // not trustworthy; committing a baseline from it could delete real
            // data on the peer.
            throw IOException("本机扫描不完整（有目录无法读取），本轮不进行同步")
        }

        val plan = Planner.plan(listOf(local, peerManifest))
        val agreedAt = clock()
        val applied = ArrayList<String>()
        val agreed = ArrayList<String>()
        val skipped = ArrayList<String>()
        val errors = ArrayList<String>()

        val actions = plan.resolutions.sortedBy { it.path }
        var index = 0
        for (resolution in actions) {
            index++
            onProgress(Progress.Applying(index, actions.size, resolution.path))
            val choice = runCatching { decisions.decide(resolution) }
                .getOrElse { Decisions.Choice.Skip }
            try {
                when (choice) {
                    is Decisions.Choice.Adopt ->
                        if (applyAdopt(channel, resolution, choice.sha256, roundId, peer.deviceId)) {
                            agreed += resolution.path
                            if (resolution.devices.any {
                                    (it.deviceId == endpoint.deviceId || it.deviceId == peer.deviceId) &&
                                            it.record?.sha256 != choice.sha256
                                }
                            ) {
                                applied += resolution.path
                            }
                        } else {
                            skipped += resolution.path
                        }

                    Decisions.Choice.DeleteEverywhere -> {
                        skipped += resolution.path
                        errors += "${resolution.path}: 删除操作未绑定到已确认的文件状态"
                    }

                    is Decisions.Choice.ConfirmedDelete ->
                        if (applyDelete(
                                channel,
                                resolution,
                                roundId,
                                peer.deviceId,
                                choice.snapshot,
                            )
                        ) {
                            agreed += resolution.path
                            if (resolution.devices.any {
                                    (it.deviceId == endpoint.deviceId || it.deviceId == peer.deviceId) &&
                                            it.record != null
                                }
                            ) {
                                applied += resolution.path
                            }
                        } else {
                            skipped += resolution.path
                        }

                    Decisions.Choice.Skip -> {
                        skipped += resolution.path
                    }

                    Decisions.Choice.SkipOutsideScope -> {
                        skipped += resolution.path
                    }

                    Decisions.Choice.KeepBaseline -> agreed += resolution.path
                }
            } catch (e: IOException) {
                errors += "${resolution.path}: ${e.message}"
            }
        }

        channel.sendJson(
            FrameType.DONE,
            DoneMessage(
                roundId = roundId,
                agreedAt = agreedAt,
                paths = agreed,
                skipped = skipped,
                errors = errors,
            ),
        )
        val ack = channel.receive() ?: throw IOException("对端在确认同步结果前断开")
        when (ack.type) {
            FrameType.DONE_ACK -> {
                val doneAck = ControlJson.decodeFromString<DoneAck>(
                    ack.payload.toString(Charsets.UTF_8)
                )
                if (doneAck.roundId != roundId || doneAck.committed != agreed.size) {
                    throw IOException("对端返回了不匹配的同步确认")
                }
            }
            FrameType.ERROR -> {
                val error = ControlJson.decodeFromString<org.fcitx.fcitx5.android.lib.sync.protocol.ErrorMessage>(
                    ack.payload.toString(Charsets.UTF_8)
                )
                throw IOException("对端提交基线失败: ${error.message}")
            }
            FrameType.FILE_ERROR -> {
                val error = ControlJson.decodeFromString<FileError>(ack.payload.toString(Charsets.UTF_8))
                throw IOException("对端提交基线失败: ${error.reason}")
            }
            else -> throw IOException("对端对 DONE 返回了意外的帧 ${ack.type}")
        }
        endpoint.commitRoundAndSave(agreedAt, agreed)
        channel.sendJson(
            FrameType.DONE_COMMIT_ACK,
            DoneCommitAck(roundId, agreed.size),
        )
        onProgress(Progress.Finished)
        return RoundReport(
            roundId = roundId,
            applied = applied,
            skipped = skipped,
            errors = errors,
            peerDeviceId = peer.deviceId,
            peerDeviceName = peer.deviceName,
        )
    }

    /**
     * Read-only coordinator round: exchange manifests, plan, then leave.
     *
     * Nothing is written on either side — not a file, not a baseline, not
     * `state.json` — so the caller can paint the whole tree from real hashes
     * before the user decides anything. The peer sees a round end without a
     * [DoneMessage] and reports it as [RoundReport.previewed] rather than as a
     * failure.
     */
    fun runPreviewClient(
        channel: SecureChannel,
        groupHandle: String,
        onProgress: (Progress) -> Unit = {},
    ): PreviewReport = endpoint.withRoundLock {
        runPreviewClientLocked(channel, groupHandle, onProgress)
    }

    private fun runPreviewClientLocked(
        channel: SecureChannel,
        groupHandle: String,
        onProgress: (Progress) -> Unit,
    ): PreviewReport {
        val roundId = Proofs.randomHex(bytes = 8)
        val peer = channel.clientHandshake(
            groupKey,
            endpoint.deviceId,
            endpoint.deviceName,
            groupHandle,
        )
        onProgress(Progress.Scanning)
        val scan = endpoint.scan(forceRehash = true)
        var local = endpoint.manifest()

        onProgress(Progress.Exchanging)
        sendManifest(channel, roundId, local)
        val peerManifest = readManifest(channel)?.manifest
            ?: throw IOException("对端未发送清单")
        if (peerManifest.deviceId == endpoint.deviceId) {
            throw IOException("对端与本机设备 ID 相同，无法同步")
        }
        endpoint.reconcilePendingCommit(peerManifest)
        local = endpoint.manifest()

        val plan = Planner.plan(listOf(local, peerManifest))
        // Conflicts are exactly the files a user has to look at, so fetch the
        // peer's side of them while the connection is open. Everything else
        // can be described by hash and timestamp alone.
        val peerContents = fetchConflictContents(
            channel = channel,
            roundId = roundId,
            plan = plan,
            peerManifest = peerManifest,
            local = local,
        )
        channel.send(FrameType.BYE, ByteArray(0))
        onProgress(Progress.Finished)
        return PreviewReport(
            peerDeviceId = peer.deviceId,
            peerDeviceName = peer.deviceName,
            scanComplete = scan.complete,
            local = local,
            peer = peerManifest,
            plan = plan,
            peerContents = peerContents,
        )
    }

    /**
     * Pulls the peer's copy of every conflicting path, up to the preview's
     * budget.
     *
     * Reuses the ordinary FILE_REQ path, so the peer needs no special case:
     * from its side this is an ordinary request it serves and forgets. The
     * first refusal ends the pass — a file the peer would not serve leaves the
     * stream in a known state only if nothing follows it.
     */
    private fun fetchConflictContents(
        channel: SecureChannel,
        roundId: String,
        plan: SyncPlan,
        peerManifest: DeviceManifest,
        local: DeviceManifest,
    ): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        val conflicts = plan.resolutions
            .filter { it.state == FileState.CONFLICT || it.state == FileState.DELETE_CONFLICT }
            .sortedBy { it.path }
        for (resolution in conflicts) {
            if (out.size >= PREVIEW_CONTENT_MAX_FILES) break
            val theirs = peerManifest.files[resolution.path] ?: continue
            if (theirs.size > PREVIEW_CONTENT_MAX_BYTES) continue
            // Only a version this device does not already hold is worth pulling.
            if (local.files[resolution.path]?.sha256 == theirs.sha256) continue
            val bytes = fetchPeerBytes(channel, roundId, resolution.path, theirs.sha256) ?: break
            if (bytes.size.toLong() == theirs.size) out[resolution.path] = bytes
        }
        return out
    }

    /** One FILE_REQ answered into memory; null when the peer refuses or changed. */
    private fun fetchPeerBytes(
        channel: SecureChannel,
        roundId: String,
        path: String,
        sha256: String,
    ): ByteArray? {
        channel.sendJson(
            FrameType.FILE_REQ,
            FileRequest(roundId = roundId, path = path, expectedSha256 = sha256),
        )
        val first = channel.receive() ?: return null
        if (first.type != FrameType.FILE_META) return null
        val meta = ControlJson.decodeFromString<FileMeta>(first.payload.toString(Charsets.UTF_8))
        if (meta.path != path || meta.sha256 != sha256) return null
        return runCatching { receiveChunks(channel, meta) }.getOrNull()
    }

    /**
     * Converges both devices on [sha256].
     *
     * The planner's `needsContent` flag describes the state it saw, but a user
     * decision can override it (a "restore" adopts a surviving copy over a
     * pending delete). What actually matters is each side's current content,
     * so this compares the real hashes from the resolution instead of
     * trusting the flag.
     *
     * @return true when the path converged on this device and the peer; false
     *   when it was skipped (a third device holds the winner, or the peer is
     *   already correct and this device is too).
     */
    private fun applyAdopt(
        channel: SecureChannel,
        resolution: FileResolution,
        sha256: String,
        roundId: String,
        peerId: String,
    ): Boolean {
        // Locate the holder by content, not by the planner's candidate list:
        // a "restore" decision adopts a surviving copy over a pending delete,
        // and that resolution deliberately carries no candidates.
        val holder = resolution.devices.firstOrNull { it.record?.sha256 == sha256 }
            ?: return false
        val sourceDevice = holder.deviceId
        val sourceRecord = holder.record ?: return false
        val localState = resolution.devices.first { it.deviceId == endpoint.deviceId }
        val peerState = resolution.devices.firstOrNull { it.deviceId == peerId } ?: return false
        val localHas = localState.record?.sha256
        val peerHas = peerState.record?.sha256

        return when (sourceDevice) {
            peerId -> {
                if (localHas == sha256) return true
                pull(
                    channel = channel,
                    path = resolution.path,
                    sha256 = sha256,
                    size = sourceRecord.size,
                    sourceMtime = sourceRecord.mtime,
                    backupFirst = localHas != null,
                    expectedTargetSha256 = localHas,
                    roundId = roundId,
                )
            }

            endpoint.deviceId -> {
                if (peerHas == sha256) return true
                push(
                    channel = channel,
                    path = resolution.path,
                    mtime = sourceRecord.mtime,
                    backupFirst = peerHas != null,
                    expectedTargetSha256 = peerHas,
                    roundId = roundId,
                )
            }

            else -> false // a third device holds the winner; N-way rounds are P4
        }
    }

    /**
     * Removes the file on both devices, keeping a local trash copy each.
     *
     * Driven by what each side actually holds: a device that already
     * tombstoned the path is not asked to delete it again.
     */
    private fun applyDelete(
        channel: SecureChannel,
        resolution: FileResolution,
        roundId: String,
        peerId: String,
        expected: DeleteSnapshot,
    ): Boolean {
        if (DeleteSnapshot.capture(resolution) != expected) {
            throw IOException("确认后文件状态已变化，请重新读取清单并确认删除")
        }
        val localState = resolution.devices.first { it.deviceId == endpoint.deviceId }
        val peerState = resolution.devices.firstOrNull { it.deviceId == peerId } ?: return false
        val localExpectedSha = localState.record?.sha256
        val peerExpectedSha = peerState.record?.sha256
        val actualLocalSha = endpoint.applier.hashOf(resolution.path)
        if (actualLocalSha != localExpectedSha) {
            throw StalePathException(resolution.path, localExpectedSha, actualLocalSha)
        }
        val peerHas = peerExpectedSha != null
        channel.sendJson(
            FrameType.DELETE_REQ,
            DeleteRequest(roundId, resolution.path, peerExpectedSha),
        )
        val reply = channel.receive() ?: throw IOException("对端在删除确认前断开")
        if (reply.type == FrameType.FILE_ERROR) {
            val body = ControlJson.decodeFromString<FileError>(
                reply.payload.toString(Charsets.UTF_8)
            )
            throw IOException(body.reason)
        }
        if (reply.type == FrameType.STALE) {
            val stale = ControlJson.decodeFromString<Stale>(
                reply.payload.toString(Charsets.UTF_8)
            )
            throw IOException("对端文件已变化 (${stale.path})，请重新读取清单")
        }
        if (reply.type != FrameType.DELETE_RESULT) {
            throw IOException("对端对删除请求返回了意外的帧 ${reply.type}")
        }
        val result = ControlJson.decodeFromString<DeleteResult>(
            reply.payload.toString(Charsets.UTF_8)
        )
        if (result.path != resolution.path || result.removed != peerHas) {
            throw IOException("对端没有删除预期版本，请重新读取清单")
        }
        endpoint.removeFile(
            resolution.path,
            roundId,
            expectedSha256 = localExpectedSha,
            verifyExpected = true,
        )
        return true
    }

    private fun pull(
        channel: SecureChannel,
        path: String,
        sha256: String,
        size: Long,
        sourceMtime: Long,
        backupFirst: Boolean,
        expectedTargetSha256: String?,
        roundId: String,
    ): Boolean {
        if (size > Chunk.MAX_FILE_BYTES) throw IOException("文件过大，未同步: $path")
        if (endpoint.applier.hashOf(path) != expectedTargetSha256) {
            throw IOException("本机目标文件在同步前发生变化: $path")
        }
        channel.sendJson(
            FrameType.FILE_REQ,
            FileRequest(
                roundId = roundId,
                path = path,
                expectedSha256 = sha256,
                expectedTargetSha256 = expectedTargetSha256,
                backupFirst = backupFirst,
            ),
        )
        val first = channel.receive() ?: throw IOException("对端在传输开始前断开")
        when (first.type) {
            FrameType.SOURCE_CHANGED -> {
                val body = ControlJson.decodeFromString<SourceChanged>(
                    first.payload.toString(Charsets.UTF_8)
                )
                throw IOException("来源已变化（现在为 ${body.currentSha256.take(8)}），本轮跳过")
            }

            FrameType.FILE_ERROR -> {
                val body = ControlJson.decodeFromString<FileError>(
                    first.payload.toString(Charsets.UTF_8)
                )
                throw IOException(body.reason)
            }

            FrameType.FILE_META -> Unit
            else -> throw IOException("对端对文件请求返回了意外的帧 ${first.type}")
        }
        val meta = ControlJson.decodeFromString<FileMeta>(first.payload.toString(Charsets.UTF_8))
        if (meta.path != path || meta.sha256 != sha256) {
            throw IOException("对端给出的哈希与计划不一致")
        }
        if (meta.expectedTargetSha256 != expectedTargetSha256 ||
            meta.backupFirst != backupFirst ||
            !meta.verifyExpectedTarget
        ) {
            throw IOException("对端返回的目标版本约束与计划不一致")
        }
        val bytes = receiveChunks(channel, meta)
        endpoint.receiveFile(
            path = path,
            bytes = bytes,
            mtime = if (meta.mtime > 0) meta.mtime else sourceMtime,
            roundId = roundId,
            backupFirst = meta.backupFirst,
            expectedTargetSha256 = meta.expectedTargetSha256,
            verifyExpectedTarget = meta.verifyExpectedTarget,
        )
        return true
    }

    private fun push(
        channel: SecureChannel,
        path: String,
        mtime: Long,
        backupFirst: Boolean,
        expectedTargetSha256: String?,
        roundId: String,
    ): Boolean {
        val bytes = endpoint.applier.read(path)
        val sha = Hashing.sha256(bytes)
        val current = endpoint.current.local[path]?.sha256
        if (current != sha) {
            throw IOException("本机文件在传输前发生变化，本轮跳过")
        }
        channel.sendJson(
            FrameType.FILE_META,
            FileMeta(
                path = path,
                size = bytes.size.toLong(),
                sha256 = sha,
                mtime = mtime,
                backupFirst = backupFirst,
                expectedTargetSha256 = expectedTargetSha256,
                verifyExpectedTarget = true,
            ),
        )
        val readyFrame = channel.receive() ?: throw IOException("对端在接收文件前断开")
        when (readyFrame.type) {
            FrameType.FILE_READY -> {
                val ready = ControlJson.decodeFromString<FileReady>(
                    readyFrame.payload.toString(Charsets.UTF_8)
                )
                if (ready.path != path || ready.sha256 != sha) {
                    throw IOException("对端接收确认与文件不一致")
                }
            }
            FrameType.FILE_ERROR -> {
                val error = ControlJson.decodeFromString<FileError>(
                    readyFrame.payload.toString(Charsets.UTF_8)
                )
                throw IOException(error.reason)
            }
            FrameType.STALE -> {
                val stale = ControlJson.decodeFromString<Stale>(
                    readyFrame.payload.toString(Charsets.UTF_8)
                )
                throw IOException("目标文件已变化 (${stale.path})，请重新读取清单")
            }
            else -> throw IOException("对端对 FILE_META 返回了意外的帧 ${readyFrame.type}")
        }
        sendChunks(channel, bytes)
        channel.sendJson(FrameType.FILE_DONE, FileDone(path = path, sha256 = sha))
        val reply = channel.receive() ?: throw IOException("对端在写入确认前断开")
        when (reply.type) {
            FrameType.FILE_ACK -> {
                val ack = ControlJson.decodeFromString<FileAck>(
                    reply.payload.toString(Charsets.UTF_8)
                )
                if (ack.path != path || ack.sha256 != sha) {
                    throw IOException("对端确认的文件与发送内容不一致")
                }
            }
            FrameType.FILE_ERROR -> {
                val error = ControlJson.decodeFromString<FileError>(
                    reply.payload.toString(Charsets.UTF_8)
                )
                throw IOException(error.reason)
            }
            FrameType.STALE -> {
                val stale = ControlJson.decodeFromString<Stale>(
                    reply.payload.toString(Charsets.UTF_8)
                )
                throw IOException("目标文件已变化 (${stale.path})，请重新读取清单")
            }
            else -> throw IOException("对端对文件写入返回了意外的帧 ${reply.type}")
        }
        return true
    }

    // ---------------------------------------------------------------- server

    /**
     * Reactive side. Reads the peer's manifest, sends its own, then serves
     * requests until the coordinator's [DoneMessage] arrives.
     *
     * A preview round arrives here unchanged: the peer sends BYE instead of
     * DONE, and the round is reported as [RoundReport.previewed] rather than
     * as a peer that vanished. One code path, so the manifest exchange cannot
     * drift between a preview and a real round.
     */
    fun runServer(
        channel: SecureChannel,
        onProgress: (Progress) -> Unit = {},
        firstFrame: FrameCodec.Frame? = null,
    ): RoundReport = endpoint.withRoundLock {
        runServerLocked(channel, onProgress, firstFrame)
    }

    private fun runServerLocked(
        channel: SecureChannel,
        onProgress: (Progress) -> Unit,
        firstFrame: FrameCodec.Frame?,
    ): RoundReport {
        val peer = channel.serverHandshake(
            groupKey,
            endpoint.deviceId,
            endpoint.deviceName,
            firstFrame,
        )
        onProgress(Progress.Scanning)
        val scan = endpoint.scan(forceRehash = true)
        val incoming = readManifest(channel) ?: throw IOException("对端未发送清单")
        if (incoming.manifest.deviceId == endpoint.deviceId) {
            throw IOException("对端与本机设备 ID 相同，无法同步")
        }
        // The coordinator owns the round id, so both devices file backups and
        // trash under the same directory name.
        val roundId = incoming.roundId
        endpoint.reconcilePendingCommit(incoming.manifest)
        sendManifest(channel, roundId, endpoint.manifest())

        val applied = ArrayList<String>()
        val errors = ArrayList<String>()
        var pending: PendingReceive? = null
        var report: RoundReport? = null
        var sawDone = false

        while (true) {
            val frame = channel.receive() ?: break
            try {
                when (frame.type) {
                    FrameType.FILE_REQ -> serveFile(channel, frame.payload, roundId)
                    FrameType.FILE_META -> {
                        val ready = beginReceive(frame.payload)
                        pending = ready
                        channel.sendJson(
                            FrameType.FILE_READY,
                            FileReady(ready.meta.path, ready.meta.sha256),
                        )
                    }
                    FrameType.FILE_CHUNK -> pending = appendChunk(pending, frame.payload)
                    FrameType.FILE_DONE -> {
                        val done = pending ?: throw IOException("没有进行中的文件")
                        pending = null
                        val fileDone = ControlJson.decodeFromString<FileDone>(
                            frame.payload.toString(Charsets.UTF_8)
                        )
                        if (fileDone.path != done.meta.path) {
                            throw IOException("FILE_DONE 路径与接收文件不一致")
                        }
                        finishReceive(done, frame, roundId)
                        applied += done.meta.path
                        channel.sendJson(
                            FrameType.FILE_ACK,
                            FileAck(done.meta.path, done.meta.sha256),
                        )
                    }
                    FrameType.DELETE_REQ -> {
                        val request = ControlJson.decodeFromString<DeleteRequest>(
                            frame.payload.toString(Charsets.UTF_8)
                        )
                        if (request.roundId != roundId) {
                            throw IOException("删除请求属于另一轮同步")
                        }
                        val removed = endpoint.removeFile(
                            request.path,
                            roundId,
                            expectedSha256 = request.expectedSha256,
                            verifyExpected = true,
                        )
                        if (removed) applied += request.path
                        channel.sendJson(
                            FrameType.DELETE_RESULT,
                            DeleteResult(request.path, removed),
                        )
                    }
                    FrameType.DONE -> {
                        val done = ControlJson.decodeFromString<DoneMessage>(
                            frame.payload.toString(Charsets.UTF_8)
                        )
                        if (done.roundId != roundId) {
                            throw IOException("DONE 属于另一轮同步")
                        }
                        if (!scan.complete) {
                            throw IOException("对端扫描不完整，本轮不提交基线")
                        }
                        if (done.paths.size != done.paths.toSet().size) {
                            throw IOException("DONE 含有重复路径")
                        }
                        if (pending != null) throw IOException("DONE 前仍有未完成的文件")
                        val allowedPaths = incoming.manifest.files.keys +
                                incoming.manifest.tombstones.keys +
                                incoming.manifest.baseline.keys +
                                endpoint.current.local.keys +
                                endpoint.current.tombstones.keys +
                                endpoint.current.baseline.keys
                        for (path in done.paths) {
                            endpoint.applier.assertSyncablePath(path)
                            if (path !in allowedPaths) {
                                throw IOException("DONE 包含未出现在本轮清单中的路径: $path")
                            }
                        }
                        endpoint.commitRoundWithJournal(roundId, done.agreedAt, done.paths)
                        channel.sendJson(
                            FrameType.DONE_ACK,
                            DoneAck(done.roundId, done.paths.size),
                        )
                        val commitAckFrame = channel.receive()
                            ?: throw IOException("对端未确认本机已提交基线")
                        if (commitAckFrame.type != FrameType.DONE_COMMIT_ACK) {
                            throw IOException("期望最终基线确认，收到帧 ${commitAckFrame.type}")
                        }
                        val commitAck = ControlJson.decodeFromString<DoneCommitAck>(
                            commitAckFrame.payload.toString(Charsets.UTF_8)
                        )
                        if (commitAck.roundId != roundId ||
                            commitAck.committed != done.paths.size
                        ) {
                            throw IOException("对端最终基线确认与本轮不匹配")
                        }
                        endpoint.acknowledgeRoundCommit(roundId)
                        errors += done.errors
                        sawDone = true
                        report = RoundReport(
                            roundId = done.roundId,
                            applied = applied,
                            skipped = done.skipped,
                            errors = errors,
                            peerDeviceId = peer.deviceId,
                            peerDeviceName = peer.deviceName,
                        )
                    }
                    FrameType.BYE -> break
                    else -> throw IOException("意外的帧类型 ${frame.type}")
                }
            } catch (e: IOException) {
                if (frame.type == FrameType.FILE_META ||
                    frame.type == FrameType.FILE_CHUNK ||
                    frame.type == FrameType.FILE_DONE
                ) {
                    pending = null
                }
                errors += e.message ?: "传输失败"
                if (e is StalePathException) {
                    channel.sendJson(FrameType.STALE, Stale(e.path, e.actualSha256))
                } else {
                    // Keep the round going: one bad file must not strand the rest.
                    channel.sendJson(FrameType.FILE_ERROR, FileError("", e.message ?: "传输失败"))
                }
            }
        }
        onProgress(Progress.Finished)
        if (!scan.complete) {
            errors += "本机扫描不完整，本轮未提交删除判定"
        }
        report?.let { return it }
        // Nothing was written and no error was seen: the peer ran a preview.
        val previewed = applied.isEmpty() && errors.isEmpty()
        return RoundReport(
            roundId = roundId,
            applied = applied,
            skipped = emptyList(),
            errors = if (previewed) errors else errors + "对端未发送完成消息",
            peerDeviceId = peer.deviceId,
            peerDeviceName = peer.deviceName,
            previewed = previewed,
        )
    }

    private fun serveFile(channel: SecureChannel, payload: ByteArray, roundId: String) {
        val request = ControlJson.decodeFromString<FileRequest>(payload.toString(Charsets.UTF_8))
        try {
            if (request.roundId != roundId) throw IOException("文件请求属于另一轮同步")
            PathGuard.normalize(request.path)
            val bytes = runCatching { endpoint.applier.read(request.path) }
                .getOrElse { throw IOException("无法读取 ${request.path}: ${it.message}") }
            val sha = Hashing.sha256(bytes)
            if (request.expectedSha256 != null && request.expectedSha256 != sha) {
                channel.sendJson(
                    FrameType.SOURCE_CHANGED,
                    SourceChanged(request.path, sha),
                )
                return
            }
            val mtime = File(endpoint.root, request.path).lastModified()
            channel.sendJson(
                FrameType.FILE_META,
                FileMeta(
                    path = request.path,
                    size = bytes.size.toLong(),
                    sha256 = sha,
                    mtime = mtime,
                    backupFirst = request.backupFirst,
                    expectedTargetSha256 = request.expectedTargetSha256,
                    verifyExpectedTarget = request.verifyExpectedTarget,
                ),
            )
            sendChunks(channel, bytes)
            channel.sendJson(FrameType.FILE_DONE, FileDone(request.path, sha))
        } catch (e: IOException) {
            channel.sendJson(FrameType.FILE_ERROR, FileError(request.path, e.message ?: "读取失败"))
        }
    }

    // ------------------------------------------------------------- transfers

    private fun sendChunks(channel: SecureChannel, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val length = minOf(Chunk.MAX_CHUNK_BYTES, bytes.size - offset)
            val data = bytes.copyOfRange(offset, offset + length)
            channel.send(FrameType.FILE_CHUNK, Chunk.encode(offset.toLong(), data, length))
            offset += length
        }
    }

    private fun receiveChunks(channel: SecureChannel, meta: FileMeta): ByteArray {
        val out = java.io.ByteArrayOutputStream(
            minOf(meta.size, Chunk.MAX_CHUNK_BYTES.toLong()).toInt().coerceAtLeast(1024)
        )
        var expectedOffset = 0L
        while (true) {
            val frame = channel.receive() ?: throw IOException("传输中断")
            when (frame.type) {
                FrameType.FILE_CHUNK -> {
                    val (offset, data) = Chunk.decode(frame.payload)
                    if (offset != expectedOffset) {
                        throw IOException("分块偏移不连续：期望 $expectedOffset，收到 $offset")
                    }
                    if (out.size().toLong() + data.size > Chunk.MAX_FILE_BYTES) {
                        throw IOException("接收内容超过上限")
                    }
                    out.write(data)
                    expectedOffset += data.size
                }

                FrameType.FILE_DONE -> {
                    val done = ControlJson.decodeFromString<FileDone>(
                        frame.payload.toString(Charsets.UTF_8)
                    )
                    val bytes = out.toByteArray()
                    val sha = Hashing.sha256(bytes)
                    if (sha != done.sha256 || sha != meta.sha256) {
                        throw IOException("校验失败：内容哈希与声明不一致")
                    }
                    if (meta.size >= 0 && bytes.size.toLong() != meta.size) {
                        throw IOException("校验失败：长度与声明不一致")
                    }
                    return bytes
                }

                FrameType.FILE_ERROR -> throw IOException(
                    ControlJson.decodeFromString<FileError>(frame.payload.toString(Charsets.UTF_8))
                        .reason
                )

                else -> throw IOException("传输期间出现意外的帧 ${frame.type}")
            }
        }
    }

    private data class PendingReceive(
        val meta: FileMeta,
        val out: java.io.ByteArrayOutputStream,
        var offset: Long,
    )

    private fun beginReceive(payload: ByteArray): PendingReceive {
        val meta = ControlJson.decodeFromString<FileMeta>(payload.toString(Charsets.UTF_8))
        PathGuard.normalize(meta.path)
        endpoint.applier.assertSyncablePath(meta.path)
        if (!meta.verifyExpectedTarget) throw IOException("文件元数据缺少目标版本校验")
        val actualTargetSha = endpoint.applier.hashOf(meta.path)
        if (actualTargetSha != meta.expectedTargetSha256) {
            throw StalePathException(meta.path, meta.expectedTargetSha256, actualTargetSha)
        }
        if (meta.size > Chunk.MAX_FILE_BYTES) throw IOException("对端声明了过大的文件")
        return PendingReceive(meta, java.io.ByteArrayOutputStream(), 0L)
    }

    private fun appendChunk(pending: PendingReceive?, payload: ByteArray): PendingReceive {
        val state = pending ?: throw IOException("未收到 FILE_META 就收到了分块")
        val (offset, data) = Chunk.decode(payload)
        if (offset != state.offset) {
            throw IOException("分块偏移不连续：期望 ${state.offset}，收到 $offset")
        }
        if (state.out.size().toLong() + data.size > Chunk.MAX_FILE_BYTES) {
            throw IOException("接收内容超过上限")
        }
        state.out.write(data)
        state.offset += data.size
        return state
    }

    private fun finishReceive(pending: PendingReceive, frame: FrameCodec.Frame, roundId: String) {
        val done = ControlJson.decodeFromString<FileDone>(frame.payload.toString(Charsets.UTF_8))
        val bytes = pending.out.toByteArray()
        val sha = Hashing.sha256(bytes)
        if (sha != done.sha256 || sha != pending.meta.sha256) {
            throw IOException("校验失败：内容哈希与声明不一致 (${pending.meta.path})")
        }
        if (bytes.size.toLong() != pending.meta.size) {
            throw IOException("校验失败：长度与声明不一致 (${pending.meta.path})")
        }
        endpoint.receiveFile(
            path = pending.meta.path,
            bytes = bytes,
            mtime = pending.meta.mtime,
            roundId = roundId,
            backupFirst = pending.meta.backupFirst,
            expectedTargetSha256 = pending.meta.expectedTargetSha256,
            verifyExpectedTarget = pending.meta.verifyExpectedTarget,
        )
    }

    // -------------------------------------------------------------- manifests

    /**
     * Manifests are paged at [MANIFEST_PAGE_ENTRIES]; the frame limit is 1 MiB
     * and a large `data/rime` would otherwise exceed it in one message.
     */
    private fun sendManifest(channel: SecureChannel, roundId: String, manifest: DeviceManifest) {
        val paths = (manifest.files.keys + manifest.tombstones.keys + manifest.baseline.keys)
            .sorted()
        val pages = if (paths.isEmpty()) listOf(emptyList()) else {
            paths.chunked(MANIFEST_PAGE_ENTRIES)
        }
        pages.forEachIndexed { index, pagePaths ->
            val page = ManifestPage(
                roundId = roundId,
                deviceId = manifest.deviceId,
                deviceName = manifest.deviceName,
                generatedAt = manifest.generatedAt,
                last = index == pages.lastIndex,
                files = pagePaths.mapNotNull { p -> manifest.files[p]?.let { p to it } }.toMap(),
                tombstones = pagePaths.mapNotNull { p -> manifest.tombstones[p]?.let { p to it } }.toMap(),
                baseline = pagePaths.mapNotNull { p -> manifest.baseline[p]?.let { p to it } }.toMap(),
            )
            channel.sendJson(FrameType.MANIFEST, page)
        }
    }

    private data class IncomingManifest(val roundId: String, val manifest: DeviceManifest)

    /** @return null when the peer closed before sending anything. */
    private fun readManifest(channel: SecureChannel): IncomingManifest? {
        val first = channel.receive() ?: return null
        if (first.type != FrameType.MANIFEST) {
            throw IOException("期望清单，收到帧 ${first.type}")
        }
        val firstPage = decodePage(first)
        if (!ROUND_ID_PATTERN.matches(firstPage.roundId)) {
            throw IOException("对端清单包含无效的同步轮次 ID")
        }
        val files = LinkedHashMap(firstPage.files)
        val tombstones = LinkedHashMap(firstPage.tombstones)
        val baseline = LinkedHashMap(firstPage.baseline)
        var page = firstPage
        while (!page.last) {
            val frame = channel.receive() ?: throw IOException("清单在传输中途断开")
            if (frame.type != FrameType.MANIFEST) {
                throw IOException("期望清单，收到帧 ${frame.type}")
            }
            page = decodePage(frame)
            if (page.deviceId != firstPage.deviceId ||
                page.roundId != firstPage.roundId ||
                page.deviceName != firstPage.deviceName ||
                page.generatedAt != firstPage.generatedAt
            ) {
                throw IOException("对端在清单分页中途更换了轮次或设备信息")
            }
            files.putAll(page.files)
            tombstones.putAll(page.tombstones)
            baseline.putAll(page.baseline)
        }
        return IncomingManifest(
            roundId = firstPage.roundId,
            manifest = DeviceManifest(
                deviceId = firstPage.deviceId,
                deviceName = firstPage.deviceName,
                files = files,
                tombstones = tombstones,
                baseline = baseline,
                generatedAt = firstPage.generatedAt,
            ),
        )
    }

    private fun decodePage(frame: FrameCodec.Frame): ManifestPage =
        ControlJson.decodeFromString(frame.payload.toString(Charsets.UTF_8))

    sealed interface Progress {
        data object Idle : Progress
        data object Scanning : Progress
        data object Exchanging : Progress
        data class Applying(val index: Int, val total: Int, val path: String) : Progress
        data object Finished : Progress
    }

    companion object {
        const val MANIFEST_PAGE_ENTRIES = 2_000
        private val ROUND_ID_PATTERN = Regex("[0-9a-f]{16}")

        /** Largest file a preview will pull for the diff view. */
        const val PREVIEW_CONTENT_MAX_BYTES = 512L * 1024

        /** Cap on how many conflicting files one preview transfers. */
        const val PREVIEW_CONTENT_MAX_FILES = 32
    }
}
